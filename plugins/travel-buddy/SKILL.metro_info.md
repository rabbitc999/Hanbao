# metro_info 用法

用户问站点、线路的**信息**（不是路线）时用这个，比如客村有哪些线、13 号线几节编组、13 号线几点末班、广州地铁有哪些线。

## 调用方式

```json
{"action":"invoke","name":"metro_info","arguments":{"city":"广州","kind":"line","query":"13号线"}}
```

## 参数

- `city`：可传中文、拼音或缩写；自动按 GPS 识别；不传用设置里的默认城市。
- `kind`：`station` 查站点、`line` 查线路、`network` 线网概览、`auto`（默认）自动判断。`kind=network` 时 `query` 可留空。
- `query`：站名（如 `客村`）或线路名（如 `13号线`、`G13`、纯数字 `13`）。

## 返回与解读

- 线路结果含：编组 `formation`、最高时速 `speed`、开通年份 `year`、运营公司 `operator`、首末班 `open`、站数 `station_count`、交路 `terminals`、发车间隔 `headway`、拥挤时段 `crowd`。
- 站点结果含：途经线路 `lines`、是否换乘 `transfer`。
- 结果里的 `text` 是可直接念给用户的一句话摘要；**这些数据是静态资料，不是实时拥挤度**，说拥挤时段时说明一般、通常。
- 工具只返回文字，**不含网页链接**，也不要自己补链接。
- 找不到线路或站点时返回 `ok=false` 与提示，按提示换个说法或让用户看网络概览。
