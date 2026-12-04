AI前沿快递使用 `python3 -m tools.migrations.ai_digest_migration` 只读预检，确认精确差异后追加 `--apply`，初始化来源与智能体草稿并增加菜单、设置角色按钮权限。保持人员角色分配由系统管理维护。完成模型测试发布、设置保存及服务开关后运行，见[操作说明](../../docs/20261106-开发-AI前沿快递/接口与启用说明.md)。

面试官精确职位范围：`.local/operator-venv/bin/python -m tools.migrations.interviewer_job_migration` 默认只读预检；核对源分类、目标职位、无对应职位的旧关联及投递快照差异后，在协调切换窗口显式加 `--apply`。新增兼容结构和一次性迁移完成记录，平台只新增配置按钮及原职位查询/保存角色的按钮授权，不改员工角色。保留旧分类，不提供危险的一键删表回滚；优先前向修复。隔离迁移回归：`HR_INTEGRATION=true .local/operator-venv/bin/python -m unittest tools.test_interviewer_job_migration`。开发库已于2026-11-02应用，复检差异0，服务尚未部署；详见[升级说明](../../docs/20261102-开发-面试官精确职位范围/接口与操作说明.md)。

面试题目与公司题库：`.local/operator-venv/bin/python -m tools.migrations.interview_question_migration` 默认只读预检，`--grant-existing-roles` 预览按已有本人任务/投递详情能力继承的权限，显式 `--apply` 才写入。默认不改角色权限；仅当同时指定角色继承参数才应用预检范围。新增5表、只读题库菜单及本人备题按钮，快照位于 `.local/interview-question-metadata-<UTC时间>.json`，`--rollback <快照>` 冲突检查后仅撤销本轮新增元数据并保留业务数据。不登记静态Dataset数据库执行关系。开发库已按授权应用，复检差异0；快照已保存，详见[操作说明](../../docs/20261028-开发-面试题目与公司题库/接口与操作说明.md)。

公司地址与线下面试：`.local/operator-venv/bin/python -m tools.migrations.meeting_arrangement_migration` 预检，`--apply`增加公司地址列表及预约地址两个兼容字段并将原按钮更名为“会议安排”；`--rollback-label`仅冲突检查后恢复文案，保留业务地址，无权限或消息变更。

面试意愿与投递快捷排期：使用 `.local/operator-venv/bin/python -m tools.migrations.interview_interest_migration` 只读预检；确认目标和差异后加 `--apply`，新增独立简历池、意愿表和精确菜单按钮权限。元数据快照位于 `.local/interview-interest-metadata-<UTC时间>.json`；授权后可用 `--rollback <快照路径>` 撤销未被后续修改的本轮新增元数据，保留意愿历史和预约。不授予真实员工角色、不登记数据库Dataset执行定义。离线权限继承测试：`.local/operator-venv/bin/python -m unittest tools.test_interview_interest_migration`。见[操作说明](../../docs/20261028-开发-面试意愿与投递快捷排期/接口与操作说明.md)。

# 后端工具

授权范围已移除：`python3 -m tools.migrations.remove_employee_scope_migration` 预检，追加 `--apply` 备份并清理 HR 的旧范围管理菜单、按钮、权限与 Dataset 元数据。不会修改职位、简历或历史 `hr_employee_scope` 数据；旧范围记录不再参与运行时校验。备份保存于 `.local/remove-employee-scope.json`，重复执行无变更。当前开发库已清理 18 条元数据并复检为 0；部署更新后重新登录刷新菜单。

面试会议发送确认：在 `hr-server` 使用 operator Python 运行 `python3 -m tools.migrations.meeting_dispatch_migration` 只读预检，确认目标后加 `--apply` 新增 9 个兼容字段、通知关联索引及预览／确认发送两个动作；继承原自动会议角色按钮权限，并为已拥有“会议链接”权限的招聘 HR 补齐生成、预览、确认发送、核查四项内部操作，不分配人员角色、不改岗位范围、不调用企微。元数据快照保存在 `.local/meeting-dispatch-metadata-<UTC时间>.json`；已有新企微任务时采用前向修复，不回切旧自动发送程序。默认不改企微连接能力；只有明确获准后同时追加 `--enable-wecom-api --apply`，才为唯一现有启用的 `zz` 企微连接追加 `API`，并要求其 HR 应用已声明会议和日程用途，不修改其他能力或凭据。见[数据库记录](../../docs/dbs/20261020-会议发送确认.md)。

这些文件用于数据库升级、平台登记和运维；操作说明与执行记录归档在项目根目录的 `docs`。

LiveKit新增渠道：`python3 -m tools.migrations.livekit_migration` 只读预检，授权后加 `--apply` 新增8表、2个可空关联字段及菜单/按钮/租户可用配置，不自动授予员工或角色权限。Dataset从代码/资源注册，菜单按钮到Dataset的关联只写resources/mappings，不重复登记zz_model、zz_dataset、zz_menu_button_op。每事务锁等待5秒、单语句90秒。2026-10-24已升级并纠错：首次多写75条按原快照ID精确撤销，净增125条菜单按钮配置；check及修正后重复apply均0变更，见[备份、清理命令及验收记录](../../docs/dbs/20261024-1200-LiveKit面试渠道.md)。本机使用 `.local/operator-venv/bin/python`；未启用业务开关或发布。

面试“查看记录”权限修复：在 `hr-server` 使用已有 operator Python 环境执行 `python3 -m tools.migrations.interview_record_permissions_migration` 只读预检，追加 `--apply` 仅让已有 `detail` 权限的招聘 HR（投递记录、面试安排）和审批角色（投递记录）继承同入口的 `recordDetail` 权限。保留已有记录权限，不修改员工角色、岗位范围、业务表或 `no_auth`。2026-10-21 实际补齐3条，复检新增0条；7项相关单元测试通过。快照保存于 `.local/interview-record-permissions-20261021T061746296437Z.json`，如需回退，先逐条核对快照 `after` 与当前行完全一致，再按快照ID仅撤销本次新增的 `zz_permission` 行；不撤销原详情权限。统一面试登记脚本也已同步继承逻辑。权限缓存未刷新时退出重登。

| 目录 / 文件 | 用途 |
|---|---|
| `migrations/` | 应用初始化、系统组件登记、数据库结构及平台元数据迁移 |
| `ops/` | 启动后端、安装和检查 Linux 文书转换环境 |
| `data/` | 历史数据导入、修复、测试数据清理；各脚本有专门适用范围 |
| `common/` | 初始化和迁移共享的菜单结构、图标定义 |
| `requirements.txt` | Python 工具依赖，版本沿用原配置 |

## Python 运行方式

所有 Python 命令均在 `hr-server` 目录执行，使用模块入口，不直接按脚本路径执行：

```sh
python3 -m pip install -r tools/requirements.txt
python3 -m tools.migrations.init_platform --help
python3 -m tools.migrations.offer_document_migration --help
python3 -m tools.data.rebind_application_job --help
```

2026-10-15 起工具已分类，旧的平铺路径已移除。例如 Offer 文书迁移的新入口为：

```sh
# 预检；仍会连接数据库
python3 -m tools.migrations.offer_document_migration
# 应用迁移；须按对应迁移文档确认目标环境及范围
python3 -m tools.migrations.offer_document_migration --apply
```

`init_platform` 和 `system_components` 属于迁移工具；其他工具沿用 `init_platform` 提供的配置和连接函数。配置仍读取 `hr-server/src/main/resources/app-dev.yml`，SQL 仍位于 `src/main/resources/db`，快照仍保存至 `hr-server/.local`。

多数工具无 `--apply` 时做预检；数据处理脚本包含特定批次、记录或前置条件，应先查看各自 `--help`、源码及对应 `docs/dbs` 记录。`--help` 只显示参数，部分模块仍需本地配置和 Python 依赖。回滚参数以每个脚本实际支持的选项为准。

系统名称调整使用 `python3 -m tools.migrations.application_name_migration` 预检，追加 `--apply` 将现有 HR 平台应用名称改为“智子HR招聘系统”。仅更新应用名称；备份 `.local/application-name-migration.json`，支持 `--rollback` 冲突检查后恢复。详见[数据库记录](../../docs/dbs/20261015-系统名称调整.md)。

面试线下确认使用 `python3 -m tools.migrations.offline_confirmation_migration` 预检，`--apply` 新增兼容确认来源列及 HR 登记动作，沿用招聘 HR 角色与岗位范围，不分配真实员工角色。备份 `.local/offline-confirmation-metadata.json`；`--rollback-metadata` 校验快照冲突及先应聘者确认的在途方案后，仅恢复元数据，保留业务事实和兼容列。详见[数据库记录](../../docs/dbs/20261016-0719-面试线下确认.md)。本地可使用已有 `.cache/offer-migration-venv/bin/python`（相对项目根目录）运行，运行目录仍为 `hr-server`。

## 运维命令

后端构建完成后，在 `hr-server` 目录启动独立 JAR 副本：

```sh
./tools/ops/start.sh
```

Linux 文书转换依赖的安装及检查，以下从项目根目录执行：

```sh
sudo bash hr-server/tools/ops/install_offer_documents_linux.sh
sudo -u hrapp bash hr-server/tools/ops/install_offer_documents_linux.sh --check
```

具体支持范围与部署步骤见 [Offer 文书操作说明](../../docs/20261015-开发-Offer富文本文书/接口与操作说明.md)。Python 缓存由 `.gitignore` 排除。

智能体多模型轮询使用 `python -m tools.migrations.agent_model_pool_migration` 预检，追加 `--apply` 新增 `model_ids`、`model_cursor`、版本 `model_snapshots` 及幂等选择表。只新增兼容结构，旧单模型绑定和版本不回填或修改，不新增人员授权；代码回滚时保留兼容结构与选择事实，旧代码仅使用首模型。详见[数据库记录](../../docs/dbs/20261016-1054-智能体多模型轮询.md)。

测试模型清理使用 `python -m tools.data.cleanup_test_models` 预检，追加 `--apply` 执行经核对的精确20条本机合成测试模型清理，保留阿里百炼及当前智能体绑定。先备份到 `.local/test-model-cleanup-*/`（含恢复SQL），保留解析结果与调用记录；存在新目标、在途任务或当前绑定时拒绝执行。详见[清理记录](../../docs/dbs/20261016-1109-测试模型清理.md)。

AI面试评价使用 `python -m tools.migrations.evaluation_ai_migration` 预检，追加 `--apply` 新增两项Dataset、两项既有detail按钮操作及未绑定report草稿。无业务DDL，不修改人员授权、旧模型绑定或发布版本；元数据新增记录见 `.local/evaluation-ai-migration.json`。加载新后端后，在智能体管理配置并发布“报告生成”才能使用。详见[操作说明](../../docs/20261016-开发-AI面试评价/接口与操作说明.md)。

操作按钮标红使用 `python -m tools.migrations.button_colors_migration` 预检，追加 `--apply` 将 HR 删除、停用、驳回、退回等按钮类型设为 `danger`，审批入口和通过按钮保留原色。只更新按钮类型字段，备份 `.local/button-colors-migration.json`，支持 `--rollback` 冲突检查恢复；重跑旧平台登记脚本后可幂等重用。详见[变更记录](../../docs/dbs/20261016-2124-操作按钮颜色.md)。

模型密钥加密迁移使用 `python -m tools.migrations.llm_credentials_migration` 预检，追加 `--apply` 新增 `hr_llm_credential` 并导入当前 `.local/ai-secrets/entries.json`；可用 `--credentials-file` 指定旧文件。需 JDK 21、既有 Python 依赖和与运行服务相同的主密钥配置；默认读取现有 `app-dev.yml`，支持配置中的环境变量覆盖。保留模型引用及修订，重复导入不新增记录，不打印秘密；旧文件暂留供回退，全部运行服务升级并验证后再按凭据清理流程处理。主密钥不随密文入库。详见 [变更记录](../../docs/dbs/20261016-2129-模型密钥数据库加密.md)。

### 使用手册菜单

在 `hr-server` 使用已有 operator Python 环境执行 `python3 -m tools.migrations.user_manual_migration`，默认只读检查；`--apply` 登记末尾菜单及继承工作台阅读角色，`--rollback` 按 `.local/user-manual-metadata.json` 精确快照校验并恢复。无业务表改动；使用前先构建包含 `manual/index` 的管理端，登录后刷新菜单。细节见[数据库记录](../../docs/dbs/20261017-使用手册菜单.md)。

### 面试设置菜单名称

在 `hr-server` 使用已有 operator Python 环境执行 `python3 -m tools.migrations.interview_settings_label_migration` 预检，`--apply` 仅将 `myAvailability` 菜单名称改为“面试设置”、该菜单保存按钮改为“保存面试设置”；路由、菜单ID、权限和配置数据不变。备份 `.local/interview-settings-label.json` 支持 `--rollback`，只在当前标签仍与修改结果一致时恢复。原始面试官登记与导航登记已同步新名称，避免重新登记覆盖。执行后刷新页面加载新菜单，详情见[数据库记录](../../docs/dbs/20261019-1431-面试设置菜单更名.md)。

### Offer审批的面试与简历资料

在 `hr-server` 使用已有operator环境执行 `python3 -m tools.migrations.offer_review_migration` 预检，`--apply` 在既有 `offerList.detail/download` 下增加 `offer.interviewRecord/resumeDownload` 两个Dataset和对应操作关联（最多4行）；不改按钮权限、员工角色、岗位范围或业务表。`--rollback` 按 `.local/offer-review-metadata.json` 校验冲突并删除本次新增项。须同时更新后端类、Mapping与管理端；详见[变更记录](../../docs/dbs/20261018-Offer面试简历只读资料.md)。


## 邮箱简历采集

在hr-server使用已有operator Python环境运行 `python3 -m tools.migrations.mail_capture_migration` 默认只读预检；确认目标后追加 `--apply` 新增6张兼容业务表及邮箱配置/采集菜单的模型、Dataset和按钮。不配置真实邮箱、不授权员工、不启用采集。平台元数据快照在提交前写入 `.local/mail-capture-migration-*.json`；两库事务独立，故障保留兼容结构并前向重跑。停用功能保留业务资料，无自动删除回滚。详见[数据库记录](../../docs/dbs/20261020-1648-邮箱简历采集设计.md)及[操作说明](../../docs/20261020-开发-邮箱简历采集/接口与操作说明.md)。

新建面试内部权限补齐：`python3 -m tools.migrations.schedule_creation_permissions_migration` 只读预检；获准后加 `--apply`，仅为已有 `appointmentList/plan` 权限的角色补齐 `applications`（选择简历）和 `digitalOffer`（发送数字人时段）。校验动作仍需认证且绑定既定 schedule Dataset，不改员工角色、岗位权限、no_auth 或业务记录；兼容自定义角色。快照保存于 `.local/schedule-creation-permissions-<UTC时间>.json`，回退须逐条核对当前权限与快照 after 完全一致，仅撤销快照列出的新增权限，不撤销原 plan 权限。统一面试初始化同步继承规则。权限变更后退出并重新登录刷新缓存。2026-10-23经用户明确授权应用：为hr_recruiter补齐2项，复检差异0；当前页面选择简历查询返回2条可安排记录，无权限错误，未提交排期。验证：`python3 -B -m unittest tools.test_schedule_creation_permissions`，3项通过。
