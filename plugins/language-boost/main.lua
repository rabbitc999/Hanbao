-- 语言增强包：on_prompt 读配置后才决定是否注入 SKILL。
-- 五档风格文案放在 styles/ 下，强度只影响痕迹轻重，不覆盖安全边界与角色设定。

local STYLE_FILES = {
  ['温柔'] = 'styles/gentle.md',
  ['傲娇'] = 'styles/tsundere.md',
  ['文艺'] = 'styles/literary.md',
  ['简洁'] = 'styles/concise.md',
  ['毒舌'] = 'styles/sarcastic.md',
}
local STYLE_NAMES = { '温柔', '傲娇', '文艺', '简洁', '毒舌' }
local asset_cache = {}

--- 读取角色级设置：on_prompt 的 ctx_json 里带 companion_settings[plugin_id]，
--- 角色值优先于全局 host_setting（后者同时充当新建角色时的模板默认值）。
---@param ctx_json string|nil 宿主传入的上下文 JSON
---@return table 角色级键值表，解析失败返回空表
local function role_settings(ctx_json)
  if type(ctx_json) ~= 'string' or ctx_json == '' then return {} end
  local ok, ctx = pcall(json.decode, ctx_json)
  if not ok or type(ctx) ~= 'table' or type(ctx.companion_settings) ~= 'table' then return {} end
  local own = ctx.companion_settings['language-boost']
  return type(own) == 'table' and own or {}
end

--- 读取插件设置：角色级优先，空值回落到全局设置与默认值
---@param overrides table 角色级设置表
---@param key string 键名
---@param fallback any 缺省值
---@return string 设置值或默认值
local function setting(overrides, key, fallback)
  local value = overrides[key]
  if value == nil or value == '' then value = host_setting(key) end
  return value == '' and (fallback or '') or tostring(value or '')
end

--- 读取并缓存指定风格的文案
---@param style string 风格名
---@return any 处理结果
local function style_text(style)
  local path = STYLE_FILES[style]
  if not path then return '' end
  if asset_cache[path] == nil then
    asset_cache[path] = host_read_asset(path) or ''
  end
  return asset_cache[path]
end

--- 按中英文逗号/分号/顿号拆分列表并去空白
---@param raw string 原始字符串
---@return string[] 词列表
local function split_words(raw)
  local words = {}
  for token in tostring(raw or ''):gmatch('[^,，;；、]+') do
    local word = token:gsub('^%s+', ''):gsub('%s+$', '')
    if word ~= '' then words[#words + 1] = word end
  end
  return words
end

--- on_prompt hook：按上下文决定注入的提示词片段
---@param ctx_json string 上下文 JSON 字符串
---@return string 含 inject_skill/fragment 的 JSON
function on_prompt(ctx_json)
  local overrides = role_settings(ctx_json)
  if setting(overrides, 'enabled', 'true') ~= 'true' then
    return json.encode({ inject_skill = false, fragment = '' })
  end
  local level = math.floor(tonumber(setting(overrides, 'intensity', '3')) or 0)
  if level < 1 then
    return json.encode({ inject_skill = false, fragment = '' })
  end
  if level > 5 then level = 5 end
  local style = setting(overrides, 'style', '温柔')
  if not STYLE_FILES[style] then
    local fallback = STYLE_NAMES[1]
    for _, name in ipairs(STYLE_NAMES) do
      if style == name then fallback = name end
    end
    style = STYLE_FILES[style] and style or fallback
  end
  local guide = style_text(style)
  if guide == '' then
    return json.encode({ inject_skill = false, fragment = '' })
  end

  local scope = setting(overrides, 'scope', '仅助手回复')
  local strict = setting(overrides, 'strict', '软性偏好')
  local language = setting(overrides, 'language', '中文')
  local extra = setting(overrides, 'extra')
  local banned = split_words(setting(overrides, 'banned'))

  -- ---- 片段拼装：长文案统一由 string.lua 提供，输出与迁移前逐字一致 ----
  local parts = {}
  parts[#parts + 1] = strings.get('prompt_header', style, level, scope, strict, language)
  parts[#parts + 1] = strings.get('style_guide', style, guide)
  if strict == '硬性要求' then
    parts[#parts + 1] = strings.get('constraint_hard')
  else
    parts[#parts + 1] = strings.get('constraint_soft')
  end
  if extra ~= '' then
    parts[#parts + 1] = strings.get('custom_extra', extra)
  end
  if #banned > 0 then
    parts[#parts + 1] = strings.get('banned_words', table.concat(banned, '、'))
  end
  if setting(overrides, 'show_hint', 'false') == 'true' then
    parts[#parts + 1] = strings.get('hint_suffix', style)
  end
  parts[#parts + 1] = strings.get('priority_note')

  return json.encode({ inject_skill = true, fragment = table.concat(parts, '\n\n') })
end

--- on_settings_changed hook：设置变更后清理缓存
---@param key string 键名
---@param value any 值
---@return string 动作指令 JSON
function on_settings_changed(key, value)
  asset_cache = {}
  return json.encode({ action = 'none' })
end
