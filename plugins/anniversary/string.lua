-- 纪念日插件长文案：由宿主注入的全局 strings 读取，main.lua 只留逻辑与占位符参数。

spec_brief = '管理纪念日与待办事项，可发送系统提醒'
spec_desc = '查看、新增或删除纪念日与待办事项。纪念日可设为每年重复，系统按设备当天日期计算还有几天；待办可关联某个纪念日、设截止日期并勾选完成。清单在插件画布里查看和编辑，也可由工具直接操作。用户说纪念日、重要日子、待办、提醒准备时调用本工具；普通聊天不会自动唤醒。发送系统提醒用 notify_now，是否开启系统提醒在插件设置页配置。'
action_desc = 'panel=打开清单 / anniversary_add=新增纪念日 / anniversary_delete=删除纪念日 / todo_add=新增待办 / todo_done=勾选待办 / todo_delete=删除待办 / notify_now=立即发送系统提醒 / status=只看摘要'
notify_title = '纪念日与待办提醒'
