"""LiveKit microphone-only subscription -> FunASR C++ 2pass WebSocket -> signed text events."""
import asyncio
from contextlib import suppress
from datetime import datetime
import json
import logging
import os
import time
import uuid
from urllib.parse import urlsplit

from livekit import rtc
from websockets.asyncio.client import connect
from core import AudioBuffer, BusinessClient

# Never configure SDK debug/trace, dump raw frames, or log provider response text.
logging.basicConfig(level=logging.WARNING)
LOG = logging.getLogger('hr.rtc')


class Assignment:
    def __init__(self, business, job, worker_id, asr_url):
        self.business, self.job, self.worker_id, self.asr_url = business, job, worker_id, asr_url
        self.room = rtc.Room()
        self.stopping = asyncio.Event()
        self.streams = {}
        self.tasks = set()
        self.allowed = set()
        self.failed = False
        raw = job.get('startedAt')
        self.offset_ms = max(0, int((time.time() - datetime.fromisoformat(raw.replace('Z', '+00:00')).timestamp()) * 1000)) if raw else 0
        self.started = time.monotonic()

    def milliseconds(self):
        return self.offset_ms + int((time.monotonic() - self.started) * 1000)

    async def event(self, kind, **fields):
        payload = {'jobId': self.job['jobId'], 'fence': self.job['fence'], 'workerId': self.worker_id, 'kind': kind, **fields}
        for attempt in range(3):
            try:
                return await self.business.call('event', payload)
            except Exception:
                if attempt == 2:
                    raise
                await asyncio.sleep(0.25 * (attempt + 1))

    async def gap(self):
        self.failed = True
        end = self.milliseconds()
        await self.event('gap', segmentKey=str(uuid.uuid4()), startMs=max(0, end-10000), endMs=end)

    async def recognize_window(self, buffer, identity, window, first):
        sentences, fallback_index = {}, 0
        consumed, end_ack = 0, False
        async with connect(self.asr_url, proxy=None, max_size=131072, max_queue=4, open_timeout=8, close_timeout=2, ping_interval=10) as websocket:
            await websocket.send(json.dumps({'mode': '2pass', 'chunk_size': [5, 10, 5], 'chunk_interval': 10,
                'encoder_chunk_look_back': 4, 'decoder_chunk_look_back': 0, 'audio_fs': 16000,
                'wav_name': window, 'wav_format': 'pcm', 'is_speaking': True, 'itn': True}))

            async def receive():
                nonlocal fallback_index, end_ack
                async for message in websocket:
                    result = json.loads(message)
                    if result.get('error'):
                        raise RuntimeError('ASR rejected input')
                    text = result.get('text', '')
                    if text:
                        # C++ 2pass emits several VAD sentences in one input window.
                        # Offline finalizes a sentence; is_final acknowledges the whole input.
                        index = result.get('index', fallback_index)
                        if not isinstance(index, int) or not 0 <= index <= 1000:
                            raise ValueError('ASR sentence index out of range')
                        sentence = sentences.setdefault(index, {'revision': 0, 'text': '', 'final': False,
                            'start': first if not sentences else self.milliseconds()})
                        mode = result.get('mode', '')
                        if mode in ('2pass-offline', 'offline'):
                            sentence['text'], sentence['final'] = text, True
                            fallback_index = index + 1
                        elif mode == '2pass-online' and not sentence['final']:
                            sentence['text'] += text
                        else:
                            raise RuntimeError('Unexpected ASR result order or mode')
                        if len(sentence['text']) > 8000:
                            await self.gap()
                        sentence['revision'] += 1
                        await self.event('segment', identity=identity, segmentKey=f'{window}-{index}', revision=sentence['revision'],
                            startMs=sentence['start'], endMs=self.milliseconds(), text=sentence['text'][:8000], final=sentence['final'])
                    if result.get('is_final') is True:
                        end_ack = True
                        return

            receiver = asyncio.create_task(receive())
            try:
                # Eight-second windows bound both our and the ASR server's per-session audio memory.
                while consumed < 256000:
                    chunk = await buffer.get()
                    if chunk is None:
                        break
                    if receiver.done():
                        await receiver
                        raise RuntimeError('ASR stream closed before end of input')
                    await websocket.send(chunk)
                    consumed += len(chunk)
                await websocket.send(json.dumps({'is_speaking': False}))
                await asyncio.wait_for(receiver, timeout=5)
                if not end_ack or any(s['text'] and not s['final'] for s in sentences.values()):
                    await self.gap()
            finally:
                receiver.cancel()
                with suppress(asyncio.CancelledError):
                    await receiver
        return consumed

    async def process_track(self, track, identity, done):
        stream = rtc.AudioStream(track, sample_rate=16000, num_channels=1, capacity=50, frame_size_ms=20)
        buffer = AudioBuffer()
        async def collect():
            try:
                async for event in stream:
                    if self.stopping.is_set() or done.is_set():
                        break
                    buffer.put(event.frame.data.tobytes())
            finally:
                buffer.close()
        collector = asyncio.create_task(collect())
        async def close_when_stopped():
            stop = asyncio.create_task(self.stopping.wait())
            gone = asyncio.create_task(done.wait())
            try:
                await asyncio.wait((stop, gone), return_when=asyncio.FIRST_COMPLETED)
                buffer.close()
                await stream.aclose()
            finally:
                stop.cancel()
                gone.cancel()
                await asyncio.gather(stop, gone, return_exceptions=True)
        stopper = asyncio.create_task(close_when_stopped())
        try:
            while not buffer.closed or buffer.size:
                if buffer.dropped:
                    buffer.dropped = 0
                    await self.gap()
                count = await self.recognize_window(buffer, identity, str(uuid.uuid4()), self.milliseconds())
                if not count:
                    break
        except Exception:
            LOG.warning('asr_track_interrupted job=%s', self.job['jobId'])
            await self.gap()
        finally:
            collector.cancel()
            stopper.cancel()
            await asyncio.gather(stopper, return_exceptions=True)
            with suppress(asyncio.CancelledError):
                await collector
            buffer.clear()
            await stream.aclose()

    def subscribe(self):
        for participant in self.room.remote_participants.values():
            for publication in participant.track_publications.values():
                publication.set_subscribed(participant.identity in self.allowed and publication.source == rtc.TrackSource.SOURCE_MICROPHONE)

    async def run(self):
        @self.room.on('track_subscribed')
        def track_subscribed(track, publication, participant):
            if publication.source != rtc.TrackSource.SOURCE_MICROPHONE or participant.identity not in self.allowed:
                publication.set_subscribed(False)
                return
            if publication.sid in self.streams:
                return
            done = asyncio.Event()
            self.streams[publication.sid] = done
            task = asyncio.create_task(self.process_track(track, participant.identity, done))
            self.tasks.add(task)
            # Keep completed tasks until their exceptions are collected in finally.

        @self.room.on('track_unsubscribed')
        def track_unsubscribed(track, publication, participant):
            if publication.sid in self.streams:
                self.streams[publication.sid].set()

        @self.room.on('track_published')
        def track_published(publication, participant):
            self.subscribe()

        @self.room.on('participant_connected')
        def participant_connected(participant):
            self.subscribe()

        @self.room.on('disconnected')
        def disconnected(reason):
            if not self.stopping.is_set():
                self.failed = True
            self.stopping.set()

        try:
            heartbeat = await self.event('heartbeat')
            self.allowed = set(heartbeat.get('participants', []))
            await self.room.connect(self.job['url'], self.job['token'], rtc.RoomOptions(auto_subscribe=False, connect_timeout=15))
            self.subscribe()
            while not self.stopping.is_set():
                result = await self.event('heartbeat')
                self.allowed = set(result.get('participants', []))
                self.subscribe()
                if result.get('stop'):
                    break
                try:
                    await asyncio.wait_for(self.stopping.wait(), timeout=8)
                except asyncio.TimeoutError:
                    continue
        except Exception:
            self.failed = True
            LOG.warning('transcription_interrupted job=%s', self.job['jobId'])
        finally:
            self.stopping.set()
            for signal in self.streams.values():
                signal.set()
            if self.tasks:
                try:
                    await asyncio.wait_for(asyncio.gather(*self.tasks), timeout=10)
                except Exception:
                    self.failed = True
                    for task in self.tasks:
                        task.cancel()
                    await asyncio.gather(*self.tasks, return_exceptions=True)
            try:
                await self.event('partial' if self.failed else 'complete')
            except Exception:
                LOG.warning('completion_unconfirmed job=%s', self.job['jobId'])
            await self.room.disconnect()


async def main():
    business = BusinessClient(os.environ['HR_RTC_BACKEND_URL'], os.environ['HR_RTC_CALLBACK_KEY'])
    asr_url = os.environ['HR_RTC_ASR_URL']
    parsed = urlsplit(asr_url)
    if parsed.scheme not in ('ws', 'wss') or not parsed.hostname or parsed.username or parsed.fragment:
        raise ValueError('Invalid FunASR endpoint')
    slots = int(os.getenv('HR_RTC_WORKER_SLOTS', '2'))
    if not 1 <= slots <= 32:
        raise ValueError('Invalid worker capacity')
    async def slot():
        worker_id = str(uuid.uuid4())
        while True:
            try:
                job = await business.call('claim', {'workerId': worker_id})
                if job:
                    await Assignment(business, job, worker_id, asr_url).run()
                else:
                    await asyncio.sleep(2)
            except Exception:
                LOG.warning('worker_retry')
                await asyncio.sleep(3)
    await asyncio.gather(*(slot() for _ in range(slots)))


if __name__ == '__main__':
    asyncio.run(main())
