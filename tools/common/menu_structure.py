"""Single source for HR navigation grouping, consumed by all feature operators."""
GROUPS = {
 'recruitment': ('招聘管理', '/recruitment', 'Suitcase', 10),
 'interviewCenter': ('面试管理', '/interview-center', 'VideoCamera', 20),
 'myInterview': ('我的面试', '/my-interview', 'Calendar', 30),
 'settings': ('基础设置', '/settings', 'Setting', 40),
 'operations': ('运营管理', '/operations', 'Bell', 50),
}
PARENTS = {
 'companyProfile': 'recruitment', 'jobCategoryList': 'recruitment',
 'jobList': 'recruitment', 'mailCaptureList': 'recruitment',
 'applicationList': 'recruitment', 'offerList': 'recruitment',
 'interviewQuestionBank': 'recruitment',
 'interviewerList': 'interviewCenter', 'interviewList': 'interviewCenter',
 'appointmentList': 'interviewCenter', 'meetingList': 'interviewCenter', 'evaluationList': 'interviewCenter',
 'interviewTaskList': 'myInterview', 'myAvailability': 'myInterview',
 'recruitmentConfig': 'settings', 'integrationSettings': 'settings',
 'aiDigestList': 'settings', 'smsSettings': 'settings', 'mailConnectionList': 'settings', 'agentList': 'settings', 'llmModelList': 'settings',
 'notificationList': 'operations', 'privacyRequestList': 'operations',
}
LABELS = {'recruitmentConfig': '招聘规则', 'appointmentList': '面试安排', 'myAvailability': '面试设置'}
ORDER = {key: i + 1 for group in GROUPS for i, key in enumerate(k for k, v in PARENTS.items() if v == group)}

# Keep every visible menu at the same depth visually distinct, across groups too.
MENU_ICONS = {
 'aiDigestList': 'Reading', 'smsSettings': 'ChatDotRound', 'mailConnectionList': 'MessageBox', 'mailCaptureList': 'Message',
 'interviewQuestionBank': 'Collection', 'dashboard': 'House', **{code: group[2] for code, group in GROUPS.items()},
 'system': 'Tools', 'userManual': 'Reading',
 'companyProfile': 'OfficeBuilding', 'jobCategoryList': 'Collection',
 'jobList': 'Briefcase', 'applicationList': 'Tickets', 'offerList': 'DocumentChecked',
 'interviewerList': 'UserFilled', 'interviewList': 'VideoCamera',
 'meetingList': 'Monitor', 'appointmentList': 'Calendar', 'evaluationList': 'EditPen',
 'interviewTaskList': 'Checked', 'myAvailability': 'AlarmClock',
 'recruitmentConfig': 'SetUp', 'agentList': 'Cpu',
 'llmModelList': 'Share', 'integrationSettings': 'Connection',
 'notificationList': 'Bell', 'privacyRequestList': 'Document',
 'userList': 'User', 'constantList': 'Memo', 'organization': 'School',
 'buttonList': 'Mouse', 'menuList': 'Grid', 'roleList': 'Avatar',
 'permission': 'Key', 'positionList': 'Postcard', 'rankList': 'Medal',
}

def leaf_navigation(code):
 parent = PARENTS[code]
 return {'parent_menu_id': parent, 'menu_tree': parent + '/' + code, 'menu_seq': ORDER[code], 'menu_icon': MENU_ICONS[code], **({'is_hidden': 1} if code in ('interviewList','evaluationList') else {})}

def register_groups(upsert, codes):
 """No blank future groups: register only ancestors of actual feature pages."""
 for parent in dict.fromkeys(PARENTS[c] for c in codes if c in PARENTS):
  label, path, icon, sequence = GROUPS[parent]
  upsert('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': parent,
   'menu_name': label, 'menu_tree': parent, 'parent_menu_id': '', 'menu_icon': icon,
   'router_name': 'hr_' + parent, 'router_path': path, 'component': 'Layout',
   'busi_mode': 0, 'is_hidden': 0, 'menu_seq': sequence}, ['application_id', 'client', 'menu_id'])
