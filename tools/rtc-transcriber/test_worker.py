import asyncio
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
import unittest
from unittest.mock import patch
from websockets.asyncio.server import serve
from core import AudioBuffer, BusinessClient, signature
from worker import Assignment


class CoreTests(unittest.IsolatedAsyncioTestCase):
    async def check_disconnect(self, unexpected):
        events = []

        class Business:
            async def call(self, operation, payload):
                events.append(payload['kind'])
                return {'participants': [], 'stop': True}

        class Room:
            def __init__(self):
                self.handlers = {}
                self.remote_participants = {}

            def on(self, event):
                def register(handler):
                    self.handlers[event] = handler
                    return handler
                return register

            async def connect(self, *args, **kwargs):
                if unexpected:
                    self.handlers['disconnected'](None)

            async def disconnect(self):
                self.handlers['disconnected'](None)

        with patch('worker.rtc.Room', Room):
            job = Assignment(Business(), {'jobId': 'synthetic', 'fence': 1,
                'url': 'ws://synthetic.invalid', 'token': 'synthetic'}, 'test', 'ws://synthetic.invalid')
            await job.run()
        self.assertEqual(unexpected, job.failed)
        self.assertEqual('partial' if unexpected else 'complete', events[-1])

    async def test_expected_disconnect_after_completion_does_not_mark_failure(self):
        await self.check_disconnect(False)

    async def test_unexpected_disconnect_still_marks_partial(self):
        await self.check_disconnect(True)

    async def test_audio_memory_is_bounded_and_overflow_is_accounted(self):
        buffer = AudioBuffer(max_bytes=8)
        for chunk in (b'1234', b'5678', b'abcd'):
            buffer.put(chunk)
        self.assertEqual(8, buffer.size)
        self.assertEqual(4, buffer.dropped)
        self.assertEqual(b'5678', await buffer.get())
        self.assertEqual(b'abcd', await buffer.get())
        buffer.close()
        self.assertIsNone(await buffer.get())

    async def test_oversized_chunk_does_not_break_memory_bound(self):
        buffer = AudioBuffer(max_bytes=4)
        buffer.put(b'12345678')
        self.assertEqual(4, buffer.size)
        self.assertEqual(4, buffer.dropped)
        self.assertEqual(b'5678', await buffer.get())
        buffer.clear()
        self.assertEqual(0, buffer.size)
        self.assertIsNone(await buffer.get())

    async def test_closing_silent_buffer_wakes_reader(self):
        buffer = AudioBuffer()
        pending = asyncio.create_task(buffer.get())
        await asyncio.sleep(0)
        buffer.close()
        self.assertIsNone(await asyncio.wait_for(pending, 0.1))

    def test_transport_signature_matches_jvm_vector(self):
        self.assertEqual('7d74dbf29d20766ae47b4940d8a299c21d05dfb376bbda871e5713f8a83e5853',
                         signature('x'*32, 123, 'nonce-12345678901234', 'rtc/internal/event', '{}'))
        self.assertNotEqual(signature('x'*32, 123, 'n'*16, 'rtc/internal/event', '{}'),
                            signature('x'*32, 123, 'n'*16, 'rtc/internal/claim', '{}'))

    def test_transport_accepts_http_and_https_without_a_local_exception(self):
        for endpoint in ('http://localhost:38083/context', 'http://192.168.1.20/context', 'http://example.com/context', 'https://example.com/context'):
            self.assertEqual(endpoint, BusinessClient(endpoint, 'x'*32).base)
        for endpoint in ('ftp://example.com', 'http:///missing-host', 'https://user:secret@example.com', 'https://example.com?token=x', 'https://example.com/#fragment'):
            with self.assertRaises(ValueError):
                BusinessClient(endpoint, 'x'*32)

    async def test_actual_business_callback_works_over_http(self):
        received = []
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers['Content-Length']))
                received.append((self.path, json.loads(body)))
                result = b'{"code":200,"data":{"accepted":true}}'
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(result)))
                self.end_headers()
                self.wfile.write(result)

            def log_message(self, *args):
                pass
        server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            client = BusinessClient(f'http://127.0.0.1:{server.server_port}/context', 'x'*32)
            self.assertEqual({'accepted': True}, await client.call('event', {'kind': 'heartbeat'}))
            self.assertEqual([('/context/rtc/internal/event', {'kind': 'heartbeat'})], received)
        finally:
            await asyncio.to_thread(server.shutdown)
            server.server_close()
            thread.join(timeout=2)

    async def test_websocket_preserves_online_and_final_revision(self):
        events, handshakes, audio = [], [], []

        class Business:
            async def call(self, operation, payload):
                events.append(payload)
                return {}

        async def asr(websocket):
            handshakes.append(json.loads(await websocket.recv()))
            async for message in websocket:
                if isinstance(message, bytes):
                    audio.append(message)
                else:
                    self.assertEqual({'is_speaking': False}, json.loads(message))
                    await websocket.send(json.dumps({'mode':'2pass-online', 'text':'你好', 'is_final':False}))
                    await websocket.send(json.dumps({'mode':'2pass-offline', 'text':'你好。', 'is_final':True}))
                    return

        async with serve(asr, '127.0.0.1', 0) as server:
            port = server.sockets[0].getsockname()[1]
            job = Assignment(Business(), {'jobId':'1', 'fence':1}, 'worker', f'ws://127.0.0.1:{port}')
            buffer = AudioBuffer()
            buffer.put(b'\x00\x00'*320)
            buffer.close()
            consumed = await job.recognize_window(buffer, 'opaque-participant', 'segment-1', 0)
        self.assertEqual(640, consumed)
        self.assertEqual('2pass', handshakes[0]['mode'])
        self.assertEqual(16000, handshakes[0]['audio_fs'])
        self.assertEqual(640, sum(map(len, audio)))
        self.assertEqual([1,2], [e['revision'] for e in events])
        self.assertEqual([False,True], [e['final'] for e in events])
        self.assertEqual('你好。', events[-1]['text'])
        self.assertTrue(all(e['identity']=='opaque-participant' and 'audio' not in e for e in events))

    async def test_vad_sentences_do_not_overwrite_each_other(self):
        events = []
        class Business:
            async def call(self, operation, payload):
                events.append(payload)
                return {}
        async def asr(websocket):
            await websocket.recv()
            async for message in websocket:
                if isinstance(message, str):
                    for result in [
                        {'index':0,'mode':'2pass-online','text':'第一句','is_final':False},
                        {'index':0,'mode':'2pass-offline','text':'第一句。','is_final':False},
                        {'index':1,'mode':'2pass-online','text':'第二句','is_final':False},
                        {'index':1,'mode':'2pass-offline','text':'第二句。','is_final':False},
                        {'text':'','is_final':True},
                    ]:
                        await websocket.send(json.dumps(result))
                    return
        async with serve(asr, '127.0.0.1', 0) as server:
            job = Assignment(Business(), {'jobId':'1','fence':1}, 'worker',
                f"ws://127.0.0.1:{server.sockets[0].getsockname()[1]}")
            buffer = AudioBuffer(); buffer.put(b'\x00\x00'*320); buffer.close()
            await job.recognize_window(buffer, 'opaque', 'window', 0)
        final = [e for e in events if e.get('final')]
        self.assertEqual(['第一句。','第二句。'], [e['text'] for e in final])
        self.assertEqual(['window-0','window-1'], [e['segmentKey'] for e in final])
        self.assertEqual([2,2], [e['revision'] for e in final])
        self.assertFalse(job.failed)

    async def test_unfinalized_result_marks_a_gap(self):
        events = []

        class Business:
            async def call(self, operation, payload):
                events.append(payload)
                return {}

        async def asr(websocket):
            await websocket.recv()
            async for message in websocket:
                if isinstance(message, str):
                    await websocket.send(json.dumps({'mode':'2pass-online', 'text':'unfinished', 'is_final':True}))
                    return

        async with serve(asr, '127.0.0.1', 0) as server:
            port = server.sockets[0].getsockname()[1]
            job = Assignment(Business(), {'jobId':'1', 'fence':1}, 'worker', f'ws://127.0.0.1:{port}')
            buffer = AudioBuffer()
            buffer.put(b'\x00\x00'*320)
            buffer.close()
            await job.recognize_window(buffer, 'opaque', 's1', 0)
        self.assertTrue(job.failed)
        self.assertEqual('gap', events[-1]['kind'])


if __name__ == '__main__':
    unittest.main()
