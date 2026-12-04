AI前沿快递新增基础设置列表、设置弹窗与固定详情入口，设置各类数量、提示词和接收人后可定时或立即生成发送。开发库迁移已完成且复检差异0，启用需更新运行服务、发布资讯智能体、保存设置并打开服务器开关，详见[接口与操作](../docs/20261106-开发-AI前沿快递/接口与启用说明.md)。

2026-11-05：“初筛通过简历”表达面试意愿时，在保存意愿的同一事务中向本次初筛发起人及初筛复核HR加入企微通知。接收人按当前初筛批次的实际操作记录确定，同一HR去重；自动初筛没有员工发起记录时只通知复核HR。卡片标题“收到新的面试意愿”，正文显示面试官、候选人和投递职位，“查看详情”打开该投递详情。重复表达不重复入队，取消意愿不新增消息，取消后再次表达生成新版本通知；发送前检查意愿版本、初筛批次、面试官角色及HR当前详情权限，已失效的通知不再发送。沿用现有企微队列及环境开关，无需数据迁移，后端更新后PC与独立移动端同时生效，尚未部署。定向验证：`mvn -o -nsu -Dtest=InterviewInterestNotificationRulesTest,InterviewInterestRulesTest,NotificationContentTest,InterviewNotificationRulesTest,EmployeeNotificationLinksTest test`；隔离数据库验证追加 `-Dhr.integration=true -Dtest=InterviewInterestDatabaseTest`，不发送真实消息。

2026-11-04：会议安排再次发送会通知首次发送的HR，固定原HR身份并与正式/抄送收件人去重；本次操作者独立留在发送历史，既有HR提醒日程更新原记录。PC与独立手机历史显示原HR，无数据库迁移，尚未部署。见[实施与验证](../docs/20261104-修复-会议重发通知原HR/20261104-修复-会议重发通知原HR.plan.md)。

开发环境默认停用企业微信调用：`solon.env=dev` 不执行企微通知、日程、抄送日程及会议任务，并关闭企微登录、通讯录同步、凭据验证与手动API。`test/prod` 保持原行为。开关 `hr.wecom.api-enabled` / `HR_WECOM_API_ENABLED` 可显式覆盖，修改后重启；旧的 `hr.wecom.enabled` 不能控制平台企微连接。开发端使用账号密码登录，其它招聘任务与通知渠道维持原有开关。开发实例跳过企微任务并保留回执供服务器处理；仍然共用数据库时，本地操作新建的企微任务也可能由服务器发送。见[实现及验证](../docs/20261103-修复-开发环境停用企微调用/20261103-修复-开发环境停用企微调用.plan.md)。

面试官精确职位范围（2026-11-02，本地实现，开发库已迁移、服务待升级）：新增 `hr_interviewer_job` 和独立 `hr_job.interviewer_revision`，三个入口共用配置，职位发布/撤销不改名单。普通/手动排期、快捷排期及转交/添加人员使用当前 jobId；原任务继续确认。升级前用 `.local/operator-venv/bin/python -m tools.migrations.interviewer_job_migration` 只读核对；显式 `--apply` 才新增结构、一次性展开旧分类并登记配置按钮及相应角色权限，不改员工角色。重复执行不恢复解绑或让新职位继承。平台元数据快照在 `.local/interviewer-job-metadata-*.json`，旧分类表保留。迁移和协调更新步骤见[接口操作](../docs/20261102-开发-面试官精确职位范围/接口与操作说明.md)。

新增人工面试备题与只读职位题库，复用面试出题智能体及持久化SSE过程；逐题保存所属职位，个人草稿和正式题单分开版本控制，确认与题库收录同事务。开发库只读预检5表、16项元数据（含8项拟继承角色按钮权限），已按用户后续授权完成开发库迁移及菜单权限开通，复检差异0；服务尚未发布。`python3 -m tools.migrations.interview_question_migration --grant-existing-roles` 只读预检，获授权后加 `--apply`；不加角色继承参数时只登记菜单按钮和建表。见[操作说明](../docs/20261028-开发-面试题目与公司题库/接口与操作说明.md)。

面试安排中新建面试选择简历后，仅在存在当前有效面试意愿时弹出意向面试官名单；可选定一人并切换人工面试，也可忽略后按原流程匹配。无意愿不弹窗。从投递管理进入时保留已选择或忽略的结果。PC与独立移动端一致，后端同时返回可选状态及不可安排原因；不改已有安排，无需数据迁移。

面试官新增独立“初筛通过简历”页面，可表达/取消本人面试意愿；HR在投递管理查看意愿并按阶段显示“安排面试”，跳转后自动打开原新增框并预填投递、轮次和可选面试官。PC、独立移动端均已实现。开发库已于2026-10-28完成菜单开通及面试官角色授权，复检差异0；已有会话退出重登刷新菜单。其他环境仍须先在hr-server使用operator Python运行 `python3 -m tools.migrations.interview_interest_migration` 预检，确认目标后 `--apply`，不新增真实员工角色。详见[接口与操作](../docs/20261028-开发-面试意愿与投递快捷排期/接口与操作说明.md)。

# hr-server

“初筛通过简历”中，最新面试结论为“储备”的待HR决定投递支持新增、取消本人面试意愿，PC与独立移动端的列表、详情一致。沿用当前初筛批次，无需数据迁移；更新后端即可生效。定向验证：`mvn -o -nsu -Dhr.integration=true -Dtest=InterviewInterestRulesTest,ResumePoolFieldsTest,InterviewInterestDatabaseTest test`；在 `hr-qw` 运行 `node --test tools/test-interview-interest.mjs`。

投递管理中“储备（待HR决定）”支持重新推荐职位。PC与独立移动端的推荐窗口提供“人工选择职位”，可直接选择在招职位并保存，无需配置或运行职位推荐智能体；原智能比较流程仍可使用。保存后替换岗位、重新初筛并重置为首轮，历史岗位快照、初筛及面试记录保留。人工保存复用 `recruitment.selectRecommendedJob`，只传 `id`、`expectedRevision`、`jobId`，省略 `executionId`；传入 `executionId` 时继续校验推荐结果与版本。未完成面试、初筛执行中及已有Offer流程仍限制转岗。无需数据迁移，前后端需一起更新。回归：`mvn -o -nsu -Dtest=JobRecommendationStateTest,JobRecommendationContractTest test`；隔离数据库流程追加 `-Dhr.integration=true -DreuseForks=false -Dtest=JobRecommendationDatabaseTest`。

已发出的人工面试任务按原任务内容继续确认；面试官设置的启停、分类、轮次、常规时间、日期例外及周额度只影响新匹配和新排期，不会使旧任务隐藏或失效。本人确认、HR登记和应聘者选时仍校验账号及确认权限、真实预约冲突、任务状态和双方具体时间；取消或改期须显式操作。任务保留发出时的面试官配置版本，无需数据迁移。定向隔离回归：`mvn -o -nsu -Dhr.integration=true -DreuseForks=false -Dtest=ProposalPreferenceChangesDatabaseTest,ProposalDatabaseTest,OfflineConfirmationDatabaseTest,InterviewerDashboardDatabaseTest test`。

人工评价正式提交支持可选 `ccEmployeeIds`，原评价人可追加抄送。抄送关系、正式评价和通知入队同事务提交；新增 `evaluationCopy` Dataset 和隐藏只读入口，原文件票据签发/消费均校验接收关系。升级前 `python3 -m tools.migrations.evaluation_copy_migration` 预检，确认目标后 `--apply`；脚本不授予真实员工角色或权限。`HR_EVALUATION_COPY_ENABLED=false` 可暂停并保留历史。开发库已于2026-10-26按后续授权完成迁移，复检差异0，未调整员工授权或发送消息；连接恢复后的服务级数据库联调已通过，包含普通角色接收、回滚、并发去重及票据失效；接收人无需角色权限，真实企微仍待验收。见[操作与契约](../docs/20261026-开发-面试评价抄送/接口与操作说明.md)。


视频面试页面入口和转写回调支持HTTP/HTTPS，LiveKit及FunASR支持WS/WSS；不限定HTTP/WS为本地例外，无需专门开关，推荐HTTPS/WSS与可信证书。本机可使用ws://127.0.0.1:7880及HTTP三端入口。Protobuf运行库已与LiveKit SDK对齐4.29.4，真实JVM SDK对本地LiveKit的HTTP请求已通过。

LiveKit新增渠道默认关闭，环境变量HR_LIVEKIT_ENABLED、HR_RTC_TRANSCRIPTION_ENABLED分别控制媒体及转写。新业务采用rtcMeeting/candidateRtc显式Dataset，媒体原始协议走独立签名。升级前先核对`python3 -m tools.migrations.livekit_migration`的只读差异，再经环境授权应用；不自动给员工授权。转写服务、Linux部署模板和精确依赖在[tools/rtc-transcriber](tools/rtc-transcriber/README.md)，另有[本地Docker部署及合成媒体验证](../docs/20261024-开发-LiveKit面试渠道/本地Docker部署.md)。2026-10-24已完成共享库增量升级及纠错：净增125项菜单按钮配置，首次多写的75条模型/Dataset/数据库映射已撤销，静态关联只由resources/mappings定义，重复apply为0变更，见[数据库执行记录](../docs/dbs/20261024-1200-LiveKit面试渠道.md)；未正式发布或授权员工；本机LiveKit/转写开关与实际worker已按授权启用，当前无任务待命。完整配置及限制见[接口与操作](../docs/20261024-开发-LiveKit面试渠道/接口与操作说明.md)。


工程启动、已验证能力和后续范围见[项目说明](../README.md)。

服务器若使用仓库 `scripts/cmd.sh`（部署为 `/data/workspace/hr/cmd.sh`）启动，更新后的脚本默认传入 `--hr.meeting.enabled=true`；可用 `HR_MEETING_ENABLED=false` 显式关闭，原有 `SOLON_ENV` 不变。公共配置及其他启动入口仍默认关闭自动会议。只更新本地脚本或前端环境文件不会改变已运行服务器，须备份并更新远端脚本、经授权重启，再核对进程参数。会议诊断接口及页面变更见[接口操作](../docs/20261020-调整-面试会议与日程发送/接口与操作说明.md)。

所有招聘系统企微应用通知统一发送普通文本卡片：正文依次为一行描述、人员、时间、方式（线上／线下）、地点，缺值省略对应行，底部“查看详情”进入原业务页面，不额外展示通知编号。面试邀约、安排变更、各级提醒、反馈、评价回执、简历分享及 Offer 审批均经过同一发送入口，站内通知使用相同正文。时间显示北京时间的起止时段，待选的多个时段放在同一行；线上地点仅使用原发送规则已放行的会议入口，线下显示本场保存的地址。应聘者通知不展示面试官姓名；Offer 仍不展示录用条款。动态正文按企微 UTF-8 限制逐行转义、截取，给每个有值字段保留空间。发送时将本次内容快照保存到原任务 payload，无需数据迁移；已发送通知不回填。旧版已确认的会议预览保留原签名校验，新预览采用新格式。短信及公众号继续使用供应商已配置模板，不改变外部模板协议。

验证：`mvn -o -nsu -Dtest=InterviewNotificationRulesTest,EmployeeNotificationLinksTest,OfferApprovalNotificationRulesTest,MeetingDispatchRulesTest,WecomLoginConfigurationTest test`（2026-10-20：20 项通过）。只验证消息构造和回执规则，未实际向员工发送测试消息。

2026-10-29 格式回归：`mvn -o -nsu -Dtest=NotificationContentTest,InterviewNotificationRulesTest,MeetingDispatchRulesTest,OfferApprovalNotificationRulesTest,EvaluationCopyRulesTest,CandidateProgressTest,EmployeeNotificationLinksTest test`；通知正文保存与应聘者可见范围使用 `mvn -o -nsu -Dhr.integration=true -DreuseForks=false -Dtest=InterviewParticipantDatabaseTest test` 在临时隔离 schema 中验证，不发送真实消息。

2026-10-20 用户确认所有企微通知和日程的业务入口为 `https://www.example.invalid/hr/hr-qw/`。公共配置、dev/test 私有配置及无密钥样例均采用此默认值，仍可由 `HR_EMPLOYEE_BASE_URL` 显式覆盖。面试任务完整链接示例为 `https://www.example.invalid/hr/hr-qw/#/my-interview/tasks`，其它事件保留各自业务路由。截图中错误的 `hr-qw-test` 路径进入了指向旧 VPN 地址的测试代理并超时；本次修正通知入口，远程 Nginx 和服务未修改。更新运行配置或发布新包并重新加载后生效，历史消息中的旧链接保持原内容。

人工面试排期支持过去时间补录，候选范围只校验先后顺序及最多30天跨度，默认从当前分钟开始。`schedule.preview`、`schedule.offer` 的 `durationMinutes` 留空按30分钟处理；匹配只返回足够容纳所选时长的连续范围。`schedule.offer.manualSlots` 可提交1至12项 `{startAt,durationMinutes?}`，替换自动匹配范围，按手动时段实际边界保存；仍校验面试官资格、重复/重叠、预约冲突和周额度。手动来源保存在现有确认信息中，无需新增数据库迁移。人工排期的确认期限从登记时起算24小时，历史时段可经现有“登记线下确认”形成正式预约，再记录面试完成。

排期验证：`mvn -o -nsu -Dtest=SchedulingRulesTest,ScheduleMathTest,OfflineConfirmationRulesTest test`；隔离数据库流程：`mvn -o -nsu -Dhr.integration=true -Dtest=OfflineConfirmationDatabaseTest,ProposalDatabaseTest test`。前端在 `hr-qw` 执行 `node --test tools/test-scheduling-range.mjs`、`pnpm typecheck`、`pnpm build:test`。

后端工具按 `tools/migrations`、`tools/ops`、`tools/data` 和 `tools/common` 分类，见[工具使用说明](tools/README.md)。Python 工具统一在本目录通过 `python3 -m tools.<分类>.<模块>` 运行；后端启动使用 `./tools/ops/start.sh`。

历史短信登录（现已停用）曾使用图形验证码和短信OTP。2026-10-22起采用下述公众号身份流程，不再开放旧验证码接口。

2026-10-22恢复公众号身份：公司/职位匿名浏览，候选业务使用微信会话；默认使用OpenID；2026-10-23新增 `hr.candidate.auth-mode=sms` 允许手机号验证码，旧短信会话仍拒绝。平台“时空智子大数据”的 `E5G7A4` 连接和 `E5G7A4_account` 应用提供AppID/加密LOGIN_SECRET，不再复制到 `hr.wechat.app-id/app-secret`。框架扩展 `wechat-mp.enabled=true`；HR公网来源 `HR_WECHAT_PUBLIC_ORIGIN`、H5目录 `HR_CANDIDATE_BASE_URL` 可覆盖。授权回调由公网来源与当前后端context-path生成；平台已有SSO回调保持原值。测试H5目录 `/hr/hr-h5-test`，生产 `/hr/hr-h5`。无表结构或业务数据迁移；短信端点仅在sms模式委托执行。

定向验证：`mvn -o -nsu -Dtest=PlatformWechatRulesTest,WechatIdentityRulesTest,CandidateOriginConfigurationTest test`；开发库合成验证 `mvn -o -nsu -Dhr.integration=true -DreuseForks=false -Dtest=CandidateBrowserDatabaseTest,WechatIdentityDatabaseTest,ResumeUploadDatabaseTest,OfflineAsyncIntakeDatabaseTest test`，不发送真实短信/微信消息。真实网页授权域名及微信真机投递仍需验收。

职位推荐：在 `hr-server` 目录执行 `python3 -m tools.migrations.job_recommendation_migration --apply`，新增“职位推荐”智能体草稿和投递操作登记；已有初筛审核角色继承推荐入口，无员工角色或岗位范围调整。更新已有环境也需重跑此幂等迁移，登记选择岗位操作。在智能体管理绑定模型并发布后，可从投递记录的“职位推荐”或初筛审核窗口进入，选择1至3个已发布在招职位，使用本次完整简历按匹配程度排序，展示匹配点、差距与待核实信息。默认“人工判定”，由HR核对结果并确认新旧职位及流程影响后转岗、重新初筛；原初筛／关闭阶段仍可主动选择自动模式。初筛通过后的待安排、待确认、已预约、面试中及待评价阶段也可比较，这些新增阶段仅允许人工模式；有效排期或未完成评价时暂不允许采用。面试通过、待录用确认、所有Offer阶段和其他结束阶段不开放推荐或采用（保留closed的既有能力）。岗位替换同时更新发布版本、岗位政策和投递快照，旧初筛作废；选择同一岗位也会重新初筛。无评分或首选岗位失效时保留推荐待人工处理。历史结果及调用过程保留，新的初筛结论仍须人工复核。

推荐验证：`mvn -o -nsu -Dtest=JobRecommendationContractTest test`；隔离数据库及合成模型端到端验证：`mvn -o -nsu -Dhr.integration=true -Dtest=JobRecommendationDatabaseTest test`。

职位推荐选岗后，招聘详情与职位推荐窗口均展示完整的“职位变更记录”。自动、人工选择及重新选择当前职位都会追加历史，保存前后职位名称、ID、发布版本、职位快照、操作人/发起人、时间及关联推荐和重新初筛任务；记录与选岗在同一事务提交。旧记录沿用已保存的职位 ID 与推荐结果展示，缺失的历史名称显示 ID。沿用现有事件表，无需新增迁移。前端回归在 `hr-qw` 执行 `node --test tools/test-job-change-history.mjs tools/test-job-recommendation-selection.mjs tools/test-job-selection-result.mjs`。

初筛或面试被拒绝（closed）的投递可继续从列表和详情进入“职位推荐”。只生成推荐时保留拒绝状态，实际选岗后重新初筛并将后续面试重置为首轮；原初筛、人工复核、面试结果及处理时间线全部保留。新增变更记录保存原完整投递快照、阶段和面试引用，详情可展开对照前后职位资料，历史面试不锁定新岗位的初筛改分。复用现有 JSON 和事件表，无需新增迁移；前后端须一起更新。隔离验证执行 `mvn -o -nsu -Dhr.integration=true -Dtest=JobRecommendationDatabaseTest test`。

本地 `dev` 的智能体队列作用域默认 `hr-dev`，可通过 `HR_AGENT_QUEUE_SCOPE` 覆盖；与测试服务隔离，避免开发和部署环境互相领取业务任务。模型凭据现已加密存入共享业务数据库，不依赖本机文件。

后台轮询间隔统一在 `src/main/resources/app.yml` 配置，也可在环境配置文件中覆盖同名配置项：

| 服务 | 配置项 | 默认间隔（秒） | 环境变量 |
| --- | --- | ---: | --- |
| 大模型任务队列 | `hr.agent-queue.interval-seconds` | 5 | `HR_AGENT_QUEUE_INTERVAL_SECONDS` |
| 智能体测试、发布 | `hr.agent-operation.interval-seconds` | 10 | `HR_AGENT_OPERATION_INTERVAL_SECONDS` |
| 邮箱采集 | `hr.mail-capture.interval-seconds` | 10 | `HR_MAIL_CAPTURE_INTERVAL_SECONDS` |
| Offer 文书任务 | `hr.offer.documents.interval-seconds` | 3 | `HR_OFFER_DOCUMENTS_INTERVAL_SECONDS` |
| 招聘后台任务 | `hr.worker.interval-seconds` | 30 | `HR_WORKER_INTERVAL_SECONDS` |

轮询器启动时校验配置，值须为正整数，否则启动报错。间隔从本轮执行结束起计算；首次轮询仍在 Anyline 初始化完成后分别等待 1、1、10、3、30 秒。原有启用开关保持不变，修改间隔须重启服务生效。

模型 API Key 使用现有平台 AES-256-GCM 加密，存储于 `hr_llm_credential`。服务端须稳定配置 `ZZ_EXT_CREDENTIAL_KEY` 和 `ZZ_EXT_CREDENTIAL_KEY_ID`（沿用平台外部应用凭据配置）；不要为本次升级重新生成主密钥。旧凭据导入命令见 [工具说明](tools/README.md)，部署时应先迁移再升级后端。

多层 Nginx/WAF 部署须逐层关闭 SSE 响应缓冲，并通过 `proxy_pass_header X-Accel-Buffering;` 把后端的关闭缓冲指示继续传给外层。调试附件最多6MiB，Base64 编码后约8MiB，需同时检查各层上传上限及 WAF 请求体检查上限。完整配置、WAF 注意事项、重载回滚和逐层验证见[多层 Nginx 与 WAF 流式输出配置](../docs/多层Nginx与WAF流式输出配置.md)。

Offer详情支持完整审批流转轨迹及独立“面试情况”“简历”卡片。部署新后端、Mapping和前端后，在operator环境执行 `python3 -m tools.migrations.offer_review_migration --apply` 登记只读Dataset；不新增按钮或角色授权。默认不加参数仅检查，回滚及验证见[工具说明](tools/README.md)。

历史人工范围自动匹配为空时，只要结束时间已过去且范围能容纳所填时长，仍可直接发送填写范围；后端保存历史范围来源供面试官/HR后续确认。未来或跨当前时间的空范围仍需调整或手动填写，最终预约继续校验冲突和额度。

排期冲突按实际 `[startAt,endAt)` 区间判断，无前后缓冲；相邻面试可衔接，新预约显式保存 `bufferMinutes=0`。历史记录的该字段不用于当前校验，无需回写既有预约或执行数据迁移。

### 异常日志

后端日志使用 SLF4J/Logback，控制台和滚动文件记录 INFO 及以上。按 `scripts/cmd.sh` 部署时，`logs/system.log` 收集 stdout，`logs/err/system.log` 收集 stderr；启动追加历史内容，`bash cmd.sh log` / `bash cmd.sh log -f` 同时查看两个文件。应用另有 `solon.logging.appender.file` 配置的滚动日志；当前运行文件可能名为 `logs/hr-server.log.log`，以部署后的实际文件为准。

HR 的 `RequestFailureLogging` 在平台统一异常处理内部记录未处理异常及 5xx 业务异常，返回 `X-Request-ID` 供定位，保持原响应处理流程。普通 4xx 校验、鉴权和版本冲突不打印错误堆栈。会议、日程、通知、智能体、简历、Offer 文书和邮箱任务在捕获失败时通过 `FailureLog` 记录固定事件名及任务/调用编号，供应商拒绝记录数值错误码；失败状态保存前即记录，便于定位后续保存失败。

`FailureLog` 保留异常类型、代码、SQLState、堆栈、cause 和 suppressed 链，限制异常链和堆栈长度。原始异常文案可能包含 SQL 参数、令牌、邮件正文或简历内容，因此不直接输出；调用处只传固定事件名、业务编号和状态码，不传请求/响应正文或凭据。数据库通用异常包装保留该脱敏原因链；前端仍收到原有通用提示。

验证：`mvn -o -nsu -Dtest=FailureLoggingTest,TransactionLogFilterTest,WecomMeetingRulesTest,InterviewNotificationRulesTest,AgentQueueRulesTest test`；`python3 tools/test_logging_script.py`。测试使用合成异常和临时脚本，不发送真实通知。

## H5投递身份方式（2026-10-23）

`hr.candidate.auth-mode: ${HR_CANDIDATE_AUTH_MODE:sms}` 控制身份验证，值仅允许 `openid` 或 `sms`（当前主配置默认）。重启后端后生效，H5通过 `candidateAuth.methods` 自动选择入口；不同时启用，切换后旧方式会话拒绝访问，切回原模式未过期会话可继续使用。

短信模式直接使用阿里云 SendSms（2017-05-25）。管理端进入“基础设置 → 短信配置”，填写 AccessKey ID、Secret、短信签名、验证码模板号和变量名。资料不齐时关闭发送并保存草稿；补齐必填项后打开“启用短信发送”，保存即生效。两项密钥加密保存且不回显，留空保留已有值；更换 AccessKey ID 须同时填写对应 Secret。保存和刷新均不发送短信。页面仅允许有短信菜单权限的设置管理员访问。

部署新页面前在后端目录执行 `python3 -m tools.migrations.sms_settings_migration` 预检，追加 `--apply` 新增 `hr_sms_configuration` 表及菜单，查询/保存按钮授予既有 `hr_settings` 角色，不分配人员。应用使用既有 `zz.platform.sd.auth.ext-login.credential-key`（Base64 编码的32字节密钥）加密凭据；各运行实例须使用相同主密钥及 key-id。元数据快照保存在 `.local/sms-settings-metadata-*.json`。回退先停用短信并隐藏该菜单，保留加密配置表与审计记录；勿删除密钥数据。

本次指定的模板 `SMS_482810189` 已通过阿里云只读接口确认审核通过，内容为登录验证码，唯一变量为 `code`；签名为“浙江时空智子大数据”，有效分钟数变量留空。真实短信送达仍须由指定接收手机号测试。

登录验证码仍需现有 `hr.candidate.otp-pepper`（至少32字符）和Redis。登录验证码独立于平台消息通道；业务通知仍使用既有平台消息配置及 `hr.sms.notice-template`，不能复用验证码模板发送通知。短信发送仅从数据库读取页面保存的配置；配置文件和环境变量不再提供短信账号、签名、模板及变量名。尚未保存配置时，短信发送默认停用。变量必须与已审核模板完全一致；默认仅传 `{"code":"六位验证码"}`，请在真实发送前核对模板内容。服务端通过固定 HTTPS 端点提交签名 POST，请求参数不进入 URL；仅 HTTP 成功且阿里云返回 `Code=OK` 才创建验证码挑战。拒绝请求只记录供应商错误码和请求ID，超时或网络异常不自动重试，也不记录手机号、验证码、请求体或密钥。阿里云受理不代表运营商送达，真实送达需使用指定测试手机号验收。接口和签名规则见[SendSms 文档](https://help.aliyun.com/zh/sms/developer-reference/api-dysmsapi-2017-05-25-sendsms)及[RPC 签名机制](https://help.aliyun.com/zh/document_detail/268240.html)。

验证码不回传前端、不写日志，五分钟有效，每手机号60秒冷却、每小时10次，每IP每小时30次，每次验证码最多5次校验；新验证码使上一条失效。手机号使用独立 `phone_sms` 身份映射，不按简历联系电话合并微信资料；原微信资料仍可切回 OpenID 模式查看。定向验证：`mvn -o -nsu -Dtest=AliyunSmsTest,CandidateAuthModeTest,CandidateCaptchaRulesTest test`，不发送真实短信。

部署前在后端目录运行 `python3 -m tools.migrations.candidate_auth_mode_migration` 预检；确认环境后使用 `--apply` 幂等登记 `methods` 元数据。原 `captcha/send/login` 沿用一期元数据；新环境初始化已包含 `methods`。无业务表结构变更。SSO排除列表应精确加入 `/hr/h5/candidateAuth/{methods,captcha,send,login}`（分别四条），后端仍独立校验模式、Origin、验证码与候选人会话。部署回滚可将参数设回 `openid` 并重启，保留身份数据及新增元数据，不删除记录。

验证：H5 `pnpm typecheck`、`pnpm build:test`、`pnpm build`；后端 `mvn -o -nsu -Dtest=CandidateAuthModeTest,PlatformWechatRulesTest,WechatIdentityRulesTest,CandidateCaptchaRulesTest,HttpPathsTest,CandidateOriginConfigurationTest test`。真实短信送达及微信真机OAuth需部署环境验收。

短信验证成功后的候选人会话在同一浏览器保留30天，Cookie与服务端过期时间一致，关闭页面、重开浏览器后可恢复；投递和“我的申请”／投递详情共用该会话。期限从验证成功起固定计算，访问不续期，退出或清除Cookie后需重新验证。短信验证码本身仍为五分钟、一次使用，不长期保存验证码。OpenID模式仍按微信身份查询，不要求手机号或短信验证码。历史8小时会话不自动延长，重新短信验证后使用30天期限。

H5短信发送前验证使用 [Tianai-Captcha 1.5.6](https://github.com/dromara/tianai-captcha/releases/tag/1.5.6) 核心库，Apache-2.0；不引入Spring，前端为本项目Vue 3指针事件组件，不加载第三方脚本。图片使用库自带资源，在服务器本地生成。`candidateAuth.captcha` 返回拼图和不透明 `captchaId`，`candidateAuth.send` 改为接收 `phone/captchaId/captchaTrack`，不再接收 `captchaCode`。Redis保存独立租户前缀的答案及手机号/IP绑定信息，两分钟有效、单次消费，错误同样消耗；前端不接收缺口坐标，验证成功才允许发送短信。保留图形验证原有的3秒刷新冷却、每IP每小时60次和短信发送限额。不新增端点或数据库迁移；部署时同步更新H5与后端，回退应同时恢复旧前后端协议。30天短信会话和OpenID流程不变。


公众号候选端对 `closed`、`not_hired` 统一显示“本次申请未获录用”，列表和详情提供默认感谢与祝福提示。初筛/面试拒绝说明“本次申请暂未能继续推进”；人工关闭说明“本次申请未获录用，申请已关闭”，不推断关闭原因。时间线、面试结论与站内历史拒绝通知采用委婉文案，内部原因仍保存在员工端审计中，候选端不再展示原始拒绝原因。重新进入招聘流程后不显示当前结束提示，历史时间线保留。无需数据迁移，前后端同步发布后生效；不补发历史微信消息。

验证：`mvn -o -nsu -Dtest=CandidateProgressTest,InterviewFlowTest test`；H5 `pnpm typecheck`、`pnpm build:test`。

面试官轮次设置：面试官管理与本人面试设置共用参加轮次、排除轮次，两项默认留空表示不限轮次；参加列表非空时仅匹配所选轮次，排除列表中的轮次不匹配，禁止同轮次同时参加和排除。自动匹配、手动排期和历史补录均校验，旧客户端省略字段时保留当前设置。部署前先执行 `python3 -m tools.migrations.interviewer_rounds_migration` 预检，追加 `--apply` 为业务库新增两个默认空数组的 JSONB 字段，再更新后端与前端；不改已有面试安排。新库初始化的 interviewer_schema.sql 已包含字段。验证：`mvn -o -nsu -Dtest=InterviewerRulesTest,InterviewerPreferencesContractTest,InterviewFlowTest,SchedulingRulesTest,ScheduleMathTest test`；隔离库验证 `mvn -o -nsu -Dhr.integration=true -Dtest=InterviewerPreferencesDatabaseTest test`。

## 菜单按钮与 Dataset 授权

员工端的操作权限统一由平台框架按当前租户、应用、菜单、按钮校验，所需数据集通过 `resources/mappings/hr/hr-qw.yml` 关联；同一按钮可以关联多个 Dataset。业务服务不再按固定招聘角色、岗位授权范围或排期确认期限重复判断读取权限。`interviewTaskList.detail` 已关联 `schedule.staffDetail` 与 `schedule.generateEvaluation`，无需增加角色权限或执行数据库迁移。本人任务仍验证分配关系，候选端仍验证本人记录，过期确认仍以业务状态冲突（409）拒绝写入。Offer 审批的节点角色与处理人校验属于流程规则，继续生效。

截图中的确认进度读取失败由 `HrAccess.application` 在确认期限后拒绝访问引起，面试官原有按钮权限未被撤销。本次删除该重复拦截并清理其它服务中的同类菜单权限复核；更新后端并重启后生效。只读按钮展示和后台接收人资格需要查询权限时，复用平台 `AuthRepo` 的精确按钮策略。

面试排期可通过 `schedule.offer.expiresAt` / `schedule.digitalOffer.expiresAt` 选择确认截止时间（含时区），PC 和手机安排面试页面均可选择。不填写仍默认24小时；数字人以首个时段前2分钟为上限。人工排期显式填写的截止时间不会在面试官确认时重新起算。任务列表、详情及筛选统一称为“任务状态”，按读取时的时间直接判断“应聘者确认超时”/“面试官确认超时”，两端标红，不等待后台过期任务处理；取消、已预约及完成的记录保持各自状态。沿用现有 expires_at 与确认信息字段，无需数据库迁移。

应聘者确认超时后，人工排期只要还有面试官已确认且未结束的时段，HR可在面试安排列表或详情点击“重新发送确认”。保留原方案、时段及面试官确认，确认期限重新起算24小时，并以最后一个已确认时段的结束时间为上限；应聘端仅展示尚未结束的原确认时段。取消、已预约、投递已变化或所有时段均已结束的方案不可重发。沿用 `schedule.registerConfirmation` 和原按钮权限，请求传 `id`、`expectedRevision`、`action: "resend"`；取消旧待发通知并按新版本创建应聘者确认通知，审计记录保存新旧截止时间，无需数据库迁移。

H5 职位页的“确认投递”弹窗支持“是否内推”（默认否）；开启后推荐人姓名必填，最多80字。内推信息只属于本次投递，单独上传简历不填写，复用已有简历时重新填写。选择上传新简历时保留本次投递草稿，经上传上下文保存至投递快照 `isReferral` / `referrerName`，后台解析完成后继续保留，招聘端投递详情可查看。关闭开关会清空推荐人；历史投递不补写内推信息。复用现有 JSONB 字段，无需迁移，后端与 H5、招聘端需一起更新。验证：`mvn -o -nsu -Dtest=ApplicationReferralTest test`；合成数据库流程 `mvn -o -nsu -Dhr.integration=true -Dtest=ResumeUploadDatabaseTest test`（不调用真实模型、不发送消息）。

HR 可在投递详情顶部“内推信息”中补填或修改，沿用 `applicationList.audit` 按钮权限及 `recruitment.saveReferral` 映射；使用投递版本防止覆盖并发修改，关闭内推会清空推荐人，修改前后值、操作人及时间存入事件和审计，候选人进度不展示内部修改事件。沿用现有快照与事件表，无需迁移。验证：`ApplicationReferralTest`、隔离数据库 `ApplicationReferralDatabaseTest`。

投递列表可按“是否内推”和“推荐人”组合筛选：是否内推可清空为全部；否包含历史未标记内推的投递；推荐人按姓名包含匹配，仅匹配有效内推信息。条件在数据库分页前生效，与现有状态、来源等筛选组合使用，无需数据库迁移。验证：`ApplicationReferralFilterTest`、`ApplicationReferralFilterDatabaseTest`。
