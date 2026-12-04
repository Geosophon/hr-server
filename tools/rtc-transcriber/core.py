"""Bounded transient audio and authenticated business transport. Never write audio or text logs."""
import asyncio
from collections import deque
import hashlib
import hmac
import json
import time
import uuid
import urllib.request
from urllib.parse import urlsplit


def signature(key, timestamp, nonce, path, body):
    return hmac.new(key.encode(), f'{timestamp}\n{nonce}\n{path}\n{body}'.encode(), hashlib.sha256).hexdigest()


class BusinessClient:
    def __init__(self, base, key):
        uri = urlsplit(base)
        if uri.scheme not in ('http', 'https') or not uri.hostname:
            raise ValueError('Business endpoint requires HTTP or HTTPS')
        if uri.username is not None or uri.password is not None or uri.query or uri.fragment or len(key) < 32:
            raise ValueError('Invalid endpoint or service credential')
        self.base, self.key = base.rstrip('/'), key

    def request(self, operation, payload):
        path = 'rtc/internal/' + operation
        body = json.dumps(payload, ensure_ascii=False, separators=(',', ':'))
        timestamp, nonce = int(time.time()), str(uuid.uuid4())
        request = urllib.request.Request(self.base + '/' + path, body.encode(), {
            'Content-Type': 'application/json', 'X-HR-Timestamp': str(timestamp), 'X-HR-Nonce': nonce,
            'X-HR-Signature': signature(self.key, timestamp, nonce, path, body),
        }, method='POST')
        # Refuse redirects: credentials and transcripts must not be sent to another origin.
        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                return None
        with urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect()).open(request, timeout=10) as response:
            data = response.read(262145)
            if len(data) > 262144:
                raise ValueError('Business response too large')
            result = json.loads(data)
            if result.get('code') not in (0, 200):
                raise RuntimeError('Business operation rejected')
            return result.get('data') or {}

    async def call(self, operation, payload):
        return await asyncio.to_thread(self.request, operation, payload)


class AudioBuffer:
    """16 kHz mono signed PCM16: at most ten seconds, with explicit overflow accounting."""
    def __init__(self, max_bytes=320000):
        self.max_bytes = max_bytes
        self.parts = deque()
        self.size = 0
        self.dropped = 0
        self.ready = asyncio.Event()
        self.closed = False

    def put(self, value):
        if self.closed:
            return
        if len(value) > self.max_bytes:
            self.dropped += len(value) - self.max_bytes
            value = value[-self.max_bytes:]
        while self.parts and self.size + len(value) > self.max_bytes:
            removed = self.parts.popleft()
            self.size -= len(removed)
            self.dropped += len(removed)
        self.parts.append(value)
        self.size += len(value)
        self.ready.set()

    async def get(self):
        while not self.parts:
            if self.closed:
                return None
            self.ready.clear()
            await self.ready.wait()
        value = self.parts.popleft()
        self.size -= len(value)
        return value

    def close(self):
        self.closed = True
        self.ready.set()

    def clear(self):
        self.parts.clear()
        self.size = 0
        self.close()
