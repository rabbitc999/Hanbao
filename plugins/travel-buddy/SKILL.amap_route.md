# amap_route 用法

用户说怎么去、帮我规划一下从这里走路 / 骑车 / 坐公交到某地时调用。

## 调用方式

```json
{"action":"invoke","name":"amap_route","arguments":{"origin":"北京西站","destination":"国贸","mode":"transit","city":"北京"}}
```

## 参数

- `origin`、`destination` 必填，地名或 `经度,纬度`。
- `mode`：`driving`、`walking`、`bicycling`、`transit`；不传用设置里的默认方式。
- `city`：公交模式所在城市；不传用设置里的公交默认城市。

## 返回与边界

- 返回 `distance_km`、`duration_min` 和路段 `steps`（设置里关掉详情时 steps 可为空）。
- 没配高德 Web 服务 Key 时返回 `ok=false` 与未配置提示，如实说明需要先去设置里填 Key，不要编路线。
- 请求失败或高德返回错误时按 `error` 如实转述。
- 密钥只在工具内部使用，绝不写进回答。
