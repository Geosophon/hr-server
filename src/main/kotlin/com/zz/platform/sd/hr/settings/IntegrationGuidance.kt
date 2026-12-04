package com.zz.platform.sd.hr.settings

/** Operator instructions only. Refreshing status must never call a supplier or send a message. */
internal data class IntegrationGuide(
    val owner:String,
    val checkScope:String,
    val configuration:List<String>,
    val verification:List<String>,
    val troubleshooting:List<String>
)

internal object IntegrationGuidance {
    private val platform="平台管理 → 租户列表 → zz → 配置 → 企业微信连接"
    val guides=mapOf(
        "系统视频面试" to IntegrationGuide("部署人员与招聘管理员","只读配置检查，不创建房间",listOf("配置LiveKit、TURN、可信TLS和三个前端入口；渠道默认关闭。","发布系统视频面试采集与转写告知，并单独授权新按钮。"),listOf("以合成场次验证三端入会、候场、面试官默认关闭摄像头及随机截图。"),listOf("不能通过开启全局配置代替TLS、网络、权限和真实终端验收。")),
        "系统面试文字转写" to IntegrationGuide("部署人员与模型管理员","只检查开关与服务认证，不连接ASR",listOf("部署独立转写worker与FunASR C++ 2pass实时运行时；音频仅内存处理。"),listOf("核对中文、口音、专业词、缺段和转写结束；关闭日志与音频导出。"),listOf("识别中断不等于面试失败；不留音频意味着无法事后完整补转。")),
        "邮箱简历采集" to IntegrationGuide("HR配置邮箱；部署人员维护开关及网络", "仅检查采集总开关；未检查每个邮箱、网络或登录凭据", listOf(
            "基础设置 → 邮箱采集配置：填写服务器、客户端授权凭据、负责人、文件夹及首次采集范围，单独启用邮箱。",
            "运行服务配置 HR_MAIL_CAPTURE_ENABLED 和 HR_MAIL_CAPTURE_ALLOWED_HOSTS；智能体管理发布邮件简历识别用途。"), listOf(
            "在受控邮箱放入合成邮件，按邮箱配置页测试和采集；核对采集记录、附件和去重结果。",
            "标题不能确定时才分析正文；进入简历收录后仍由HR确认。"), listOf(
            "总开关开启不表示邮箱已启用；连接失败查允许服务器、IMAP、网络及客户端授权凭据。",
            "分类待处理时检查邮件简历识别智能体的发布版本与模型；不要直接当成非简历邮件。")),
        "公众号身份" to IntegrationGuide("公众号管理员、部署人员", "仅检查平台公众号启用状态、客户端凭证及HR公网入口", listOf(
            "平台维护“时空智子大数据”公众号及其应用凭证；HR通过hr.wechat.connection-code/client-code引用。",
            "HR配置hr.wechat.public-origin与web-base-url；授权回调为公网来源加本环境后端路径及/wechat/callback。公众号后台核对网页授权域名。"), listOf(
            "在微信内由测试本人打开应聘端，完成授权、投递与认领，检查身份没有串号。"), listOf(
            "普通浏览器不能代替微信网页授权验收；域名或回调失败由公众号管理员与部署人员共同核查。")),
        "简历解析/初筛/出题/评分" to IntegrationGuide("HR配置智能体；模型管理员维护模型", "逐项检查发布版本及可用绑定模型；不在刷新时调用模型", listOf(
            "基础设置 → 大模型管理：维护地址、模型、密钥及图片/PDF能力，完成连接测试。",
            "智能体管理：简历解析、简历初筛、面试出题、报告生成分别绑定模型、测试并发布。新版数字面试由报告生成用途直接评分；旧score/review只用于历史链路。草稿保存不等于发布。"), listOf(
            "按用途用合成简历、面试记录测试文字与附件，检查结构化字段、依据和报告；正式结论由人员复核。"), listOf(
            "某用途未配置时单独处理，不以其他用途测试成功代替；发布后模型停用也会影响可用性。",
            "排队、超时或流式连接断开先看调用记录；已有后台任务时不要反复提交。")),
        "九思数字人" to IntegrationGuide("供应商、部署人员、面试管理员", "仅检查桥接与SDK配置条件；未验证供应商实际会话", listOf(
            "服务端维护已核实的桥接协议、media_bootstrap地址、API密钥、SDK协议及地址、回调密钥和允许来源。",
            "hr.agent.verified-bridge-contract 与 hr.media.verified-sdk-contract 仅在实际协议核实后开启，不能为消除提示直接勾开。"), listOf(
            "完整测试设备授权、开场、问答、恢复、停止、回调、媒体记录与最终报告，并核对来源限制。"), listOf(
            "配置齐备仍无法会话时核对供应商SDK版本、网络、回调和浏览器设备权限；不得把模拟结果作为真实验收。")),
        "企业微信通知" to IntegrationGuide("平台管理员、企微管理员、部署人员", "仅检查平台应用凭证及员工业务入口；未检查每个收件人或实际发送", listOf(
            "$platform：核对启用连接、实际HR应用编码和AgentID、对应Secret。",
            "连接详情 → 通讯录与关联：同步成员并关联平台员工；hr.notify.employee-base-url 填写当前环境HR管理端HTTPS目录。",
            "企微后台核对应用可见范围、实际消息权限和可信出口IP。"), listOf(
            "向受控测试员工产生一条获准通知，核对正文及查看详情的业务落点。"), listOf(
            "渠道受理不等于员工收到；成员未关联、停用或超出可见范围分别排查。",
            "登录成功只证明登录链路，不代表消息、日程或会议接口授权完成。")),
        "企业微信日程" to IntegrationGuide("平台管理员、企微管理员、HR", "仅检查SCHEDULE用途、凭证及业务入口；未实际创建日程", listOf(
            "$platform：接入能力开启业务接口（API），实际HR应用勾选日历与日程（SCHEDULE）。",
            "企微管理后台 → 协作 → 日程 → 可调用接口的应用：加入实际HR应用，并核对成员范围。"), listOf(
            "在受控面试中预览并确认发送，核对日程参与人、时间、链接及取消/改期结果。"), listOf(
            "平台勾选不是企微授权；日程已同步不代表面试官已接受。",
            "创建结果未知时先核查原任务及外部日程，避免重复创建。")),
        "公众号通知" to IntegrationGuide("公众号管理员、部署人员", "仅检查通知开关、基础参数及非空模板配置；不验证正式模板内容", listOf(
            "HR后端配置hr.wechat.message.enabled、templates-json和web-base-url，凭证复用同一平台公众号应用。",
            "按正式通知事件配置模板ID及字段映射；应聘者须关联本公众号身份，并满足公众号发送条件。"), listOf(
            "用受控测试应聘者验证正式模板、字段长度、消息和应聘端业务详情。"), listOf(
            "配置存在仍可因模板无效、字段超限、未关注或身份未关联而失败；受理不等于送达。",
            "结果未知先核查，不自动重发。")),
        "企业微信会议自动创建" to IntegrationGuide("平台管理员、企微管理员、部署人员；HR执行生成与发送", "仅检查运行开关、平台MEETING用途/凭证及当前查看人的企微关联；不调用企微API", listOf(
            "权限管理给招聘HR分配生成、预览、确认发送、核查四项按钮权限；权限适用于全部职位。",
            "$platform：接入能力开启业务接口（API）；实际HR应用勾选MEETING与SCHEDULE，核对AgentID和对应Secret。",
            "企微管理后台 → 协作 → 会议 → API → 可调用接口的应用：加入上述同一HR应用；日程另在协作 → 日程中授权。",
            "核对HR创建者和面试官的有效企微成员关联、应用可见范围、可信出口IP及会议使用条件。",
            "实际运行后端 hr.meeting.enabled=true；HR_MEETING_ENABLED须在服务启动时加载。当前scripts/cmd.sh默认开启并显式传参，直接java -jar或IDE须另配；旧脚本可能不同。"), listOf(
            "有权限HR选择双方已确认、尚未超过结束时间的人工预约，打开会议链接模态框，点击自动生成并等待任务结果。",
            "会议标题使用候选人姓名、岗位及面试轮次；已有会议ID时系统自动查询并绑定，弹窗每2秒显示最新动态，通常无需HR手动核查。",
            "出现真实会议链接后，核对预览的收件人、日程和通知，确认发送；分别验收外部候选人入会、员工日程和通知。",
            "刷新本页不会生成会议或发送通知；本页当前账号检查不能代替实际创建HR的身份与权限。"), listOf(
            "48002：优先核对会议API可调用应用与实际取Secret的应用是否一致；平台勾选MEETING不能代替企微后台授权。",
            "400034 / invalid meeting_start：核对会议开始时间与服务器时钟。已到或超过面试开始、尚未超过确认结束时，外部会议按当前时间＋5分钟创建；若新开始达到原结束，按原时长顺延会议结束。已超过确认结束则只能手动粘贴历史会议链接。",
            "400233等拒绝须结合企微说明判断；若为admin_userid must in attendees，核对attendees.userid包含会议管理员及正式预约面试官；其他说明不据错误码归因为权限、账号套餐或可见范围。",
            "旧版只显示统一提示，已丢失具体errmsg；更新后端后在受控场景重试才能取得新返回说明。不要为取日志直接重复发送。",
            "待配置：按当前具体原因处理开关、平台API或创建者关联；已有会议ID的未知结果自动查询原会议，连续失败6次或核对不匹配才停止转人工；无ID也须人工核对，所有未知结果均不重复创建。")),
        "Offer文书" to IntegrationGuide("部署人员、HR", "仅检查招聘与文书功能开关；未执行转换或检查字体", listOf(
            "运行服务启用招聘及hr.offer.documents.enabled；维护hr.offer.documents.soffice或服务器PATH中的soffice，安装中文字体。"), listOf(
            "用合成Offer生成PDF并导出Word，检查分页、表格、中文字体和下载权限。"), listOf(
            "开关开启不表示LibreOffice可执行；转换失败由部署人员检查程序路径、权限、字体和任务错误。"))
    )
}
