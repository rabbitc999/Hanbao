-- 联网搜索：Lua 只做薄桥接，真正的 RSS/API 请求与解析在 Kotlin（WebSearchClient）里。
-- host_web_search 是系统能力：manifest 声明 system:web_search，且宿主执行层只放行内置插件。

--- 读取插件设置，空值回落到默认值
---@param key string 键名
---@param fallback any 缺省值
---@return string 设置值或默认值
local function setting(key, fallback)
  local value = host_setting(key)
  return value == '' and (fallback or '') or value
end

--- 读取插件密钥，宿主不支持时返回空串
---@param key string 键名
---@return string 密钥或空串
local function secret(key)
  if type(host_secret_get) == 'function' then
    return host_secret_get(key) or ''
  end
  return ''
end

-- ---- 工具规格：长文案从 string.lua 读取，避免描述与代码混排 ----
--- 声明工具规格
---@return string 工具规格 JSON
function spec()
  return json.encode({
    name = 'web_search',
    brief = strings.get('spec_brief'),
    when = '用户要联网搜最新信息',
    description = strings.get('spec_description'),
    parameters = { type = 'object', properties = {
      query = { type = 'string', description = strings.get('param_query_description') },
      backend = { type = 'string', description = strings.get('param_backend_description') },
      limit = { type = 'number', description = strings.get('param_limit_description') }
    }, required = { 'query' } }
  })
end

-- ---- 工具调用：错误提示与结果模板统一走 strings.get，保证两端输出一致 ----
--- 处理工具调用
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle(args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then
    return json.encode({ ok = false, error = strings.get('error_invalid_json') })
  end

  local query = tostring(args.query or ''):gsub('^%s+', ''):gsub('%s+$', '')
  if query == '' then
    return json.encode({ ok = false, error = strings.get('error_missing_query') })
  end

  if type(host_web_search) ~= 'function' then
    return json.encode({ ok = false, error = strings.get('error_no_host') })
  end

  local backend = tostring(args.backend or setting('backend', 'auto'))
  local limit = tonumber(args.limit) or tonumber(setting('max_results', '5')) or 5
  local api_key = secret('tavily_key')
  local deepseek_key = secret('deepseek_key')

  local raw = host_web_search(json.encode({
    query = query,
    backend = backend,
    api_key = api_key,
    deepseek_key = deepseek_key,
    limit = limit,
  }))

  local pok, result = pcall(json.decode, raw)
  if not pok or type(result) ~= 'table' then
    return json.encode({ ok = false, error = strings.get('error_parse_failed') })
  end
  if not result.ok then
    return json.encode({ ok = false, error = tostring(result.error or strings.get('error_search_failed')) })
  end

  -- 把结果格式化成便于模型阅读的文本，回填后由模型生成最终自然语言回复。
  local lines = { strings.get('result_header', query, tostring(result.backend or 'bing')) }
  local hits = result.results or {}
  for i = 1, math.min(#hits, 8) do
    local hit = hits[i]
    lines[#lines + 1] = strings.get('result_item',
      i, tostring(hit.title or ''), tostring(hit.url or ''), tostring(hit.snippet or ''))
  end
  if #hits == 0 then lines[#lines + 1] = strings.get('result_empty') end

  return json.encode({
    ok = true,
    query = query,
    backend = result.backend or 'bing',
    results = hits,
    content = table.concat(lines, '\n'),
  })
end
