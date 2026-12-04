"""Synthetic local RTC checks. No business DB, real participants or hardware capture."""
import asyncio
import base64
import hashlib
import hmac
import json
import logging
import os
from pathlib import Path
import secrets
import socket
import struct
import time
import urllib.request
import uuid

from livekit import rtc

logging.disable(logging.CRITICAL)
STATE = Path(__file__).resolve().parents[3] / '.local' / 'rtc-docker'
SIGNAL_URL = os.environ.get('RTC_PROBE_SIGNAL_URL', 'ws://127.0.0.1:7880')
TURN_HOST = os.environ.get('RTC_PROBE_TURN_HOST', '127.0.0.1')


def token(keys, identity, grants):
    def part(value):
        return base64.urlsafe_b64encode(json.dumps(value, separators=(',', ':')).encode()).rstrip(b'=')
    body = part({'alg': 'HS256', 'typ': 'JWT'}) + b'.' + part({
        'iss': keys['apiKey'], 'sub': identity, 'nbf': int(time.time()) - 5,
        'exp': int(time.time()) + 300, 'video': grants,
    })
    signature = hmac.new(keys['apiSecret'].encode(), body, hashlib.sha256).digest()
    return (body + b'.' + base64.urlsafe_b64encode(signature).rstrip(b'=')).decode()


def request(keys, action, room):
    credential = token(keys, 'local-api-probe', {'roomCreate': True, 'roomList': True, 'roomAdmin': True, 'room': room})
    body = {'name': room, 'empty_timeout': 60, 'max_participants': 4} if action == 'CreateRoom' else {'room': room}
    req = urllib.request.Request('http://127.0.0.1:7880/twirp/livekit.RoomService/' + action,
        json.dumps(body).encode(), {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + credential}, method='POST')
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=8) as response:
        return json.load(response)


def turn_binding():
    transaction = secrets.token_bytes(12)
    packet = struct.pack('!HHI', 1, 0, 0x2112A442) + transaction
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as stream:
        stream.settimeout(3)
        stream.sendto(packet, (TURN_HOST, 3478))
        response, _ = stream.recvfrom(2048)
    assert len(response) >= 20 and response[8:20] == transaction
    assert struct.unpack('!H', response[:2])[0] == 0x0101, 'TURN/STUN binding failed'
    return True


async def audio_roundtrip(keys, relay=False):
    name = 'hr-local-smoke-' + uuid.uuid4().hex
    request(keys, 'CreateRoom', name)
    sender, receiver = rtc.Room(), rtc.Room()
    received, readers = asyncio.Event(), []
    count, video_count = 0, 0

    async def read(track):
        nonlocal count
        stream = rtc.AudioStream(track, sample_rate=16000, num_channels=1)
        try:
            async for frame in stream:
                if frame.frame.samples_per_channel:
                    count += 1
                if count >= 5:
                    if video_count:
                        received.set()
                    return
        finally:
            await stream.aclose()

    async def read_video(track):
        nonlocal video_count
        stream = rtc.VideoStream(track)
        try:
            async for frame in stream:
                if frame.frame.width == 320 and frame.frame.height == 180:
                    video_count += 1
                    if count >= 5:
                        received.set()
                    return
        finally:
            await stream.aclose()

    @receiver.on('track_subscribed')
    def subscribed(track, publication, participant):
        if track.kind == rtc.TrackKind.KIND_AUDIO:
            readers.append(asyncio.create_task(read(track)))
        elif track.kind == rtc.TrackKind.KIND_VIDEO:
            readers.append(asyncio.create_task(read_video(track)))

    source = rtc.AudioSource(16000, 1)
    video_source = rtc.VideoSource(320, 180)
    try:
        grants = {'roomJoin': True, 'room': name, 'canSubscribe': True, 'canPublishData': False, 'roomRecord': False}
        options = rtc.RoomOptions(connect_timeout=12)
        if relay:
            options.rtc_config = rtc.RtcConfiguration(ice_transport_type=rtc.IceTransportType.TRANSPORT_RELAY)
        await receiver.connect(SIGNAL_URL, token(keys, 'synthetic-receiver', {**grants, 'canPublish': False}), options)
        await sender.connect(SIGNAL_URL, token(keys, 'synthetic-sender', {**grants, 'canPublish': True}), rtc.RoomOptions(connect_timeout=12))
        track = rtc.LocalAudioTrack.create_audio_track('synthetic-pcm', source)
        await sender.local_participant.publish_track(track, rtc.TrackPublishOptions(source=rtc.TrackSource.SOURCE_MICROPHONE))
        video = rtc.LocalVideoTrack.create_video_track('synthetic-color-frame', video_source)
        await sender.local_participant.publish_track(video, rtc.TrackPublishOptions(source=rtc.TrackSource.SOURCE_CAMERA))
        assert not receiver.local_participant.track_publications, 'Receiving interviewer must not publish a camera'
        pixels = bytes([30, 70, 140, 255]) * (320 * 180)
        # Generated tone and color frames: no hardware capture or media files.
        import math
        for offset in range(150):
            pcm = struct.pack('<320h', *(int(1000 * math.sin(2 * math.pi * 440 * (offset * 320 + i) / 16000)) for i in range(320)))
            video_source.capture_frame(rtc.VideoFrame(320, 180, rtc.VideoBufferType.RGBA, pixels))
            await source.capture_frame(rtc.AudioFrame(pcm, 16000, 1, 320))
            if received.is_set():
                break
        await asyncio.wait_for(received.wait(), 12)
        return {'mode': 'forced-TURN' if relay else 'normal', 'receivedFrames': count, 'receivedVideoFrames': video_count, 'interviewerPublishedTracks': 0}
    finally:
        for reader in readers:
            reader.cancel()
        await asyncio.gather(*readers, return_exceptions=True)
        await sender.disconnect()
        await receiver.disconnect()
        await source.aclose()
        await video_source.aclose()
        request(keys, 'DeleteRoom', name)


async def main():
    keys = json.loads((STATE / 'credentials.json').read_text())
    result = {'signalUrl': SIGNAL_URL, 'turnHost': TURN_HOST, 'turnBinding': turn_binding()}
    result['normal'] = await asyncio.wait_for(audio_roundtrip(keys), 45)
    result['relay'] = await asyncio.wait_for(audio_roundtrip(keys, True), 45)
    output = STATE / 'rtc-probe.json'
    output.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result))


if __name__ == '__main__':
    asyncio.run(main())
