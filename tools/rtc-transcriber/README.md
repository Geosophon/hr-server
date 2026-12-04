# LiveKit 真人面试转写服务

状态：实现及本机协议验证完成；本地 Docker 及合成媒体实测进度见[本地部署记录](../../../docs/20261024-开发-LiveKit面试渠道/本地Docker部署.md)。未接通真实 HR 业务会议，未构建 worker Linux 镜像。该服务只处理授权参与者的麦克风，输出文字，不订阅摄像头/共享音轨，不写音频文件。启动无 TTS、机器人发言或录制功能。

2026-10-24最新状态：按用户指示已停止助手创建的HR后端，后端由用户自行管理；worker PID31317保留运行，两个槽位持续重试，配置匹配的后端启动后自动连接。停止后端前，真实签名领取及持续轮询已验证成功，尚无真实面试任务。私有配置位于 `.local/rtc-docker/worker-config.json`，日志为同目录worker.log。再次启动worker可在hr-server执行 `python3 tools/rtc-transcriber/deploy/run_local.py worker`；当前已运行时不要重复启动。完整状态与配置生效注意事项见本地部署记录。

在本目录创建 Python 3.12 虚拟环境，使用 `pip install -r requirements.lock` 安装。配置 `deploy/worker.example.env` 中的环境变量后运行 `python worker.py`。`HR_RTC_CALLBACK_KEY` 必须等于后端 `HR_RTC_TRANSCRIPTION_CALLBACK_KEY`；后端地址须包含实际 context-path。共享密钥只进入受限环境文件/密钥管理系统。

回调地址支持HTTP/HTTPS，FunASR支持WS/WSS，不按运行环境或主机限制HTTP/WS，也不需要额外放行开关。推荐HTTPS/WSS和可信证书。地址格式、URL内凭据拒绝、HMAC签名和不跟随重定向的规则保留。

协议测试：在 hr-server 目录执行 `python -m unittest discover -s tools/rtc-transcriber -p 'test_*.py'`。测试以本机 WebSocket 返回合成识别结果，验证实际适配器和签名；不验证模型准确率。

FunASR 使用 C++ 实时 `2pass` WebSocket 协议，输入 PCM16、16kHz、单声道，区分 online 临时文字和 offline 最终文字。参考[官方部署说明](https://github.com/modelscope/FunASR/blob/main/runtime/docs/SDK_advanced_guide_online_zh.md)。生产模型权重、运行时镜像摘要、容量与许可需要按目标环境确定。独立本地模板 `deploy/compose.local.yaml` 显式启动 FunASR 后会下载固定 ID/revision 的公开 ONNX 模型；普通业务启动不触发该下载。ASR 服务必须关闭保存输入音频、调试音频和请求正文日志；部署时实际检查运行时配置及文件系统，仅本服务不写盘不能证明 ASR 运行时不写盘。

每个任务使用独立租约和 fence，30秒租约、约8秒心跳。每路独立识别，按 LiveKit 麦克风归属区分面试官/应聘者。时间为以入会开始计算的估算区间，非逐字时间。缺段区间也是估算，未检出的网络丢失不能冒充已完整记录。每次识别窗口最多约8秒；应用 PCM 队列最多10秒；SDK 队列限制50帧。溢出、ASR断开、缺少最终结果、文字超限、worker失联标记缺段/不完整。SDK及网络底层丢包不能保证逐帧检出。无音频留存意味着缺段无法事后补转。

构建样例：`docker build --build-arg PYTHON_IMAGE='python:3.12-slim@sha256:<审核摘要>' -t hr-rtc-worker:<版本> .`。占位摘要须替换，未提供可部署的镜像承诺；按目标架构核验 LiveKit 原生轮子。Linux 部署模板见 `deploy/compose.yaml`，要求外部提供不可变镜像引用、私有配置和 TURN 证书。模板没有 Egress、录像服务或音频卷。

完整配置、迁移、权限与真实验收见[本次接口与操作说明](../../../docs/20261024-开发-LiveKit面试渠道/接口与操作说明.md)。从 hr-server 仓库单独访问时，该文档位于同级 docs 目录。
