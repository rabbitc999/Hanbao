# 出行服务

一个插件同时负责出行与位置天气：高德路线、十八城地铁规划与信息、当前位置与天气自动注入、指定城市天气查询。

## 工具

- **`amap_route`**：高德驾车、步行、骑行、公交路线，返回距离、耗时和路段摘要；可选在地图 App 打开。需要在设置里配置高德 Web 服务 Key。
- **`metro_route`**：规划十八城地铁行程：北京、上海、广州、深圳、东莞、佛山、南京、合肥、天津、徐州、成都、苏州、郑州、重庆、杭州、武汉、西安、哈尔滨。返回换乘分段、方向、站数、距离、估算时间、出站换乘、公交接驳与计价提示，以及自然语言指引。
- **`metro_info`**：站点经过哪些线、是否换乘；线路编组、最高时速、开通年份、运营公司、首末班车、站数、交路、发车间隔、拥挤时段；线网概览。只给文字，**不含网页链接**。
- **`city_weather`**：任意中英文城市名的当前天气与未来 1–7 天预报，走 Open-Meteo 地理编码与天气接口，免 API Key。

## 自动注入：当前位置与天气

- **位置**：每次发消息时，插件用缓存的 GPS 与内置行政区划表（`data/cities.json`、`data/districts.json`，OSM 2026-12-19 数据、WGS84 坐标）离线反查所在行政区，不联网；精确坐标不出本机。
- **天气**：插件每 30 分钟在后台检查一次（WorkManager 定时器 `weather`），人移动超过 5 公里或缓存超过 2 小时才重新拉取天气，否则复用缓存。发消息时只读缓存（`on_prompt` 零网络请求），不会因为等网络而卡顿。发给天气服务的只是城市中心粗坐标。
- 位置、天气都只存在本机；缓存过期不会拿旧数据冒充现在。关闭插件或关掉定位权限后，AI 就不再知道这些信息。

## 数据与实现

- 地铁每城一个 JSON：`data/beijing.json` … `data/haerbin.json`，共 18 份，由 `python tools/convert_metro_assets.py` 从线网地图数据生成；行政区划表由 `python tools/convert_admin_areas.py` 生成。
- 数据来源（GitHub 同步来源）：最新线网数据来自 https://github.com/rabbitc999/MetroPhone ；地图数据编辑与导出工具来自 https://github.com/rabbitc999/MetroEditor 。同步源为 `D:/Desktop/Workspace/MetroAndroid/app/src/main/assets/map`。
- 方向键图、距离表、换乘规则、停站、发车间隔、拥挤规则与站点坐标统一抽取；区间运行时间按列车功率模型离线预计算，运行时只查表。
- 异名站虚拟换乘与同站出站换乘按最新运营规则标注接驳方式（步行、公交接驳线路）、耗时与计价方式（连续计价时限、分段重新计费），近距步行更快时另有文字建议，不提供步行导航。
- 线路组织与时间口径在 `modules/common.lua`，行程推算与换乘分段在 `modules/routing.lua`。
- `modules/amap.lua` 提供高德优先逆地理，未配置 Key 或高德失败时自动降级到 `modules/fallback.lua`（无 Key 的 Nominatim），结果标注 `address_provider`。逆地理只在反查最近站详细地址开关打开时调用。
- `modules/geo.lua` 做离线坐标反查，`modules/weather.lua` 拉取当前位置天气并渲染注入块，`modules/city_weather.lua` 实现指定城市天气工具。
- 广州 13 号线终点站以真实信息为准为**鸦岗**（原数据里的朝阳已在源头与本插件数据同步更正）。

## 城市自动识别与 GPS 最近站

- `city` 传 `自动`、`auto`、`自动识别`、`根据位置`、`gps`（或留空）时，按 App 位置缓存的 GPS 坐标逐城算最近站，取全局最近的十八城之一；坐标不可用时用缓存里的城市名兜底。识别不出返回 `ok=false` 并提示开启定位或手动指定。
- 开启定位后，`from` 传 `@me`、`当前位置`，或打开缺省用 GPS 最近站作为起点。超出半径会拒绝，避免拿城市中心冒充用户位置。

## 权限与设置

- 权限：`location`、`secret`、`storage`、`network:restapi.amap.com`、`network:nominatim.openstreetmap.org`、`network:api.open-meteo.com`、`network:geocoding-api.open-meteo.com`、`open_uri:amapuri`。
- 设置分四组：高德服务（`amap_key`、`default_mode`、`default_city`）、路线结果（`open_in_amap`、`detail`）、地铁规划偏好（`city`、`prefer`、`depart_time`）、GPS 与地址（`use_current_as_start`、`nearest_radius_m`、`use_amap_address`）。
- 高德 Web 服务 Key 在设置里配置；密钥经 Keystore 加密，只在 Lua 栈内解密，不写日志、不进 prompt。

## 工具调用记录

每次调用 `amap_route`、`metro_route`、`metro_info` 或 `city_weather` 时，宿主都会把完整参数、结果、状态与耗时写进该插件的 Markdown 记录（最新记录在最前）。在插件设置页底部点“工具调用记录”，即可打开这份文档查看完整调用与结果，也支持另存到本机。

## 说明

估算时间不是实时运营时间；拥挤时段、发车间隔是静态规律，不是实时数据；查不到站名时工具会返回候选站，不要编造路线。通用规则见 `SKILL.md`，四个工具的调用契约分别见 `SKILL.amap_route.md`、`SKILL.metro_route.md`、`SKILL.metro_info.md`、`SKILL.city_weather.md`。
