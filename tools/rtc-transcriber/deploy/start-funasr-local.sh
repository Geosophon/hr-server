#!/usr/bin/env bash
set -euo pipefail
# Fixed public model IDs/revisions; only model weights are persisted.
server=/workspace/FunASR/runtime/websocket/build/bin/funasr-wss-server-2pass
if [[ ! -x "$server" ]]; then
  echo "Expected FunASR C++ server is absent from the selected image" >&2
  exit 2
fi
touch /workspace/models/hotwords.txt
exec "$server" \
  --download-model-dir /workspace/models \
  --model-dir damo/speech_paraformer-large-vad-punc_asr_nat-zh-cn-16k-common-vocab8404-onnx \
  --offline-model-revision v2.0.5 \
  --online-model-dir damo/speech_paraformer-large_asr_nat-zh-cn-16k-common-vocab8404-online-onnx \
  --online-model-revision v2.0.5 \
  --vad-dir damo/speech_fsmn_vad_zh-cn-16k-common-onnx \
  --vad-revision v2.0.4 \
  --punc-dir damo/punc_ct-transformer_zh-cn-common-vad_realtime-vocab272727-onnx \
  --punc-revision v2.0.5 \
  --lm-dir "" \
  --itn-dir "" \
  --decoder-thread-num 2 --model-thread-num 1 --io-thread-num 1 \
  --port 10095 --certfile "" --keyfile "" \
  --hotword /workspace/models/hotwords.txt > /dev/null
