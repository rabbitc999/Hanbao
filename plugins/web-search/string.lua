-- 联网搜索插件长文案库：与 main.lua 分离，便于独立编辑、复用与校对。
-- 边界：只提供本插件字符串键值；占位符遵循 plugin_strings_lib.lua 的 {} / {N} / {{ 规则。

-- ---- 工具规格 ----
-- 长描述供模型判断是否调用工具，改动会影响触发口径，需与测试口径一致。
spec_brief = '联网搜索最新信息与事实查证'
spec_description = '联网搜索外部世界的最新信息与事实查证：是否发布、新闻、天气、股价、赛事、政策、近期动态。用户问查询/查一下/搜一下某个外部事实且你不确定或涉及最新情况时，必须调用本工具，不要只说我去查一下。本地导航/位置/已知常识不要用。'
param_query_description = '搜索关键词，简洁明确'
param_backend_description = '可选：auto/deepseek/bing/tavily，默认用设置里的后端'
param_limit_description = '可选：返回条数 1-8，默认 5'

-- ---- 错误与结果渲染 ----
-- 边界：所有模板输出必须与迁移前的 Lua 拼接逐字一致；\n 还原结果条目的四空格缩进。
error_invalid_json = '参数不是合法 JSON'
error_missing_query = '缺少搜索词 query'
error_no_host = '当前宿主未提供联网搜索能力'
error_parse_failed = '搜索返回无法解析'
error_search_failed = '搜索失败'
-- 格式化：{0} 取查询词，{1} 取后端名（0 基索引）。
result_header = '联网搜索{0}的结果（来源：{1}）：'
-- 格式化：{} 顺序取序号/标题/链接/摘要；\n 还原多行文本。
result_item = '{}. {}\n   链接：{}\n   摘要：{}'
result_empty = '（没有找到相关结果）'
