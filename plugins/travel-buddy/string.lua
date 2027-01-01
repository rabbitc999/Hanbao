-- travel-buddy 插件文案库：位置提示、高德路线、地铁规划、地铁信息与天气工具的长文案集中维护。
-- 边界：只提供本插件字符串键值；占位符遵循 plugin_strings_lib.lua 的 {} / {N} 规则。

-- ---- 提示词注入文案：位置 ----
-- 说明：GPS 反查描述与宿主老缓存描述共用同一模板，保证两种来源口径一致。
location_hint = '用户当前所在位置：{0}'

-- ---- 工具规格：高德路线 ----
-- 说明：描述供模型选择工具，改动会影响触发口径。
amap_spec_brief = '高德驾车/步行/骑行/公交路线，返回距离耗时与路段摘要'
amap_spec_description = '用高德地图查询驾车、步行、骑行或公交路线，返回距离、耗时和路段摘要。用户说怎么去给我规划路线时用。'
amap_origin_description = '起点，经度,纬度 或地名'
amap_destination_description = '终点，经度,纬度 或地名'
amap_mode_description = 'driving/walking/bicycling/transit'
amap_city_description = '公交模式所在城市'

-- ---- 工具规格：地铁路线 ----
route_spec_description = '用十八城完整地铁网络规划路线，返回换乘分段、方向、站数、距离和估算时间；支持 GPS 最近站定位与出站换乘/公交接驳提示。'
route_from_description = '起点站名；可传 @me/当前位置 表示 GPS 最近站'
route_to_description = '终点站名'
route_city_description = '北京/上海/广州/深圳/东莞/佛山/南京/合肥/天津/徐州/成都/苏州/郑州/重庆/杭州/武汉/西安/哈尔滨，可传拼音或缩写；传自动/auto时按 GPS 坐标自动识别城市（需开启定位）'
route_use_my_location_description = '把起点设为 GPS 最近站'
route_depart_time_description = '发车时刻 HH:mm，用于发车间隔与拥挤度'
route_detail_description = '是否返回分段详情'

-- ---- 工具规格：地铁信息 ----
info_spec_description = '查询地铁信息：站点经过哪些线路、是否换乘；线路编组/最高时速/开通年份/运营公司/首末班车/站数/发车间隔/拥挤时段；或整张线网概览。只给文字数据，不含网页链接。'
info_city_description = '城市，可传中文/拼音/缩写；自动按 GPS 识别'
info_kind_description = 'station=查站点 / line=查线路 / network=线网概览；默认 auto 自动判断'
info_query_description = '站名（如 客村）或线路名（如 13号线 / G13）；kind=network 时可留空'

-- ---- 业务提示与格式化模板 ----
-- 边界：模板输出必须与迁移前的 Lua 拼接逐字一致；{0}/{1}/{2} 为 0 基位置参数。
auto_city_error = '无法自动识别城市：请先在设置里开启定位并刷新，或手动指定城市'
invalid_json_error = '参数不是合法 JSON'
city_unsupported_error = '暂不支持该城市：{0}'
gps_missing_error = 'App 位置缓存里没有 GPS 坐标，请先在设置里开启定位并刷新'
stations_hint_error = '未找到站点，试试这些站名：{0}'
same_station_guide = '两站相同，无需乘坐地铁'
unreachable_error = '两站之间暂不可达'
data_note = '区间运行时间按列车功率模型离线预计算；换乘/候车/停站/进站及出站换乘、公交接驳按运营规则估算，并标注连续/分段计价。步行建议仅按站点坐标估算，不提供步行导航。'
line_not_found_error = '未找到线路：{0}。可说网络概览看全部线路。'
station_name_required_error = '请给出站名，例如 客村。'
station_not_found_error = '未找到站点：{0}。可说网络概览或换个站名。'
network_overview_text = '{0}地铁现有 {1} 条线路：{2}。'
