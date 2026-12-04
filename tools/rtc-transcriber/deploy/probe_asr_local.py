"""Verify real local FunASR with generated Chinese speech and the actual RTC worker.

Uses macOS's installed Tingting voice. Its temporary synthetic WAV is deleted.
No microphone capture, HR database, notifications or real interview data.
"""
import asyncio
import json
import logging
from pathlib import Path
import subprocess
import sys
import tempfile
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from core import AudioBuffer
from worker import Assignment
from probe_local import STATE, request, token
from livekit import rtc

logging.disable(logging.CRITICAL)
FIXTURE = '你好，这是本地面试测试。'


def speech():
    with tempfile.TemporaryDirectory(prefix='hr-rtc-synthetic-') as directory:
        path = Path(directory) / 'generated.wav'
        subprocess.run(['say', '-v', 'Tingting', '-r', '180', '--file-format=WAVE',
            '--data-format=LEI16@16000', '-o', str(path), FIXTURE], check=True, capture_output=True, timeout=30)
        result = subprocess.run(['ffmpeg', '-v', 'error', '-i', str(path), '-f', 's16le',
            '-acodec', 'pcm_s16le', '-ar', '16000', '-ac', '1', 'pipe:1'],
            check=True, capture_output=True, timeout=15)
        if not 0 < len(result.stdout) <= 256000:
            raise ValueError('Synthetic speech must fit in one eight-second window')
        return result.stdout


class Business:
    def __init__(self, identity):
        self.identity = identity
        self.events = []
        self.ready = asyncio.Event()
        self.final = asyncio.Event()
        self.heartbeats = 0

    async def call(self, operation, payload):
        self.events.append(payload)
        if payload['kind'] == 'heartbeat':
            self.heartbeats += 1
            if self.heartbeats >= 2:
                self.ready.set()
            return {'participants': [self.identity], 'stop': False}
        if payload['kind'] == 'segment' and payload.get('final'):
            self.final.set()
        return {}

    def transcript(self):
        final = {}
        for event in self.events:
            if event['kind'] == 'segment' and event.get('final'):
                final[event['segmentKey']] = event['text']
        return ''.join(final.values())


async def direct(pcm):
    business = Business('synthetic')
    assignment = Assignment(business, {'jobId': 'synthetic-direct', 'fence': 1}, 'probe', 'ws://127.0.0.1:10096')
    buffer = AudioBuffer()
    for offset in range(0, len(pcm), 640):
        buffer.put(pcm[offset:offset + 640])
    buffer.close()
    await asyncio.wait_for(assignment.recognize_window(buffer, 'synthetic', uuid.uuid4().hex, 0), 45)
    text = business.transcript()
    assert text and ('面试' in text or '测试' in text or '你好' in text), 'Real ASR did not recognize the synthetic fixture'
    assert not assignment.failed, 'ASR reported an incomplete window'
    return text


async def through_livekit(keys, pcm):
    name, identity = 'hr-local-asr-' + uuid.uuid4().hex, 'synthetic-speaker'
    request(keys, 'CreateRoom', name)
    sender, source = rtc.Room(), rtc.AudioSource(16000, 1)
    business = Business(identity)
    job = {'jobId': 'synthetic-rtc-asr', 'fence': 1, 'url': 'ws://127.0.0.1:7880',
        'token': token(keys, 'synthetic-transcriber', {'roomJoin': True, 'room': name,
            'canSubscribe': True, 'canPublish': False, 'canPublishData': False, 'hidden': True})}
    worker = Assignment(business, job, 'local-probe', 'ws://127.0.0.1:10096')
    running = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(business.ready.wait(), 20)
        await sender.connect('ws://127.0.0.1:7880', token(keys, identity,
            {'roomJoin': True, 'room': name, 'canPublish': True, 'canSubscribe': True, 'canPublishData': False}),
            rtc.RoomOptions(connect_timeout=12))
        track = rtc.LocalAudioTrack.create_audio_track('generated-chinese-speech', source)
        publication = await sender.local_participant.publish_track(track, rtc.TrackPublishOptions(source=rtc.TrackSource.SOURCE_MICROPHONE))
        # Pre-roll silence avoids testing packet loss before subscription is negotiated.
        for _ in range(50):
            await source.capture_frame(rtc.AudioFrame(bytes(640), 16000, 1, 320))
        for offset in range(0, len(pcm), 640):
            chunk = pcm[offset:offset + 640].ljust(640, b'\x00')
            await source.capture_frame(rtc.AudioFrame(chunk, 16000, 1, 320))
        for _ in range(25):
            await source.capture_frame(rtc.AudioFrame(bytes(640), 16000, 1, 320))
        await source.wait_for_playout()
        await sender.local_participant.unpublish_track(publication.sid)
        await asyncio.wait_for(business.final.wait(), 45)
        worker.stopping.set()
        await asyncio.wait_for(running, 15)
        text = business.transcript()
        assert text and ('面试' in text or '测试' in text or '你好' in text), 'RTC path lost the synthetic Chinese speech'
        assert not worker.failed, 'RTC transcription was incomplete'
        assert not worker.room.local_participant.track_publications, 'Transcriber published a track'
        return {'text': text, 'finalSegments': sum(1 for e in business.events if e.get('final')),
            'completion': next((e['kind'] for e in reversed(business.events) if e['kind'] in ('complete', 'partial')), 'missing')}
    finally:
        worker.stopping.set()
        if not running.done():
            running.cancel()
        await asyncio.gather(running, return_exceptions=True)
        await sender.disconnect()
        await source.aclose()
        request(keys, 'DeleteRoom', name)


async def main():
    pcm = speech()
    print('Generated synthetic Chinese speech; temporary WAV removed.', flush=True)
    result = {'fixture': FIXTURE, 'pcmBytes': len(pcm), 'direct': await direct(pcm)}
    print('Real FunASR direct recognition passed.', flush=True)
    result['rtcWorker'] = await through_livekit(json.loads((STATE / 'credentials.json').read_text()), pcm)
    (STATE / 'asr-probe.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(result, ensure_ascii=False))


if __name__ == '__main__':
    asyncio.run(main())
