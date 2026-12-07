--- Conjure transport: eval-str wrapper, error surfacing, async plumbing.
-- The Conjure `conjure.eval` API contract:
--   * eval via the `eval["eval-str"]` accessor (bracket form, not dotted)
--   * the value callback key is `["on-result"]` (fires only when there is a
--     `value`; never on a Clojure exception)
--   * errors surface via the `cb` key (full nREPL response), inspecting
--     `resp.err` / `resp.ex` / `resp["root-ex"]`.

local edn = require("clara-explorer.edn")

local M = {}

local function eval_module()
  local ok, eval = pcall(require, "conjure.eval")
  if ok and eval and eval["eval-str"] then return eval end
  return nil
end

--- True when a Conjure Clojure nREPL session is connected.
function M.connected()
  local ok, server = pcall(require, "conjure.client.clojure.nrepl.server")
  if not ok or not server or not server["connected?"] then return false end
  local ok2, res = pcall(server["connected?"])
  return ok2 and res == true
end

local ESC = { ["\\"] = "\\\\", ['"'] = '\\"', ["\n"] = "\\n", ["\t"] = "\\t", ["\r"] = "\\r" }

--- Serialize a Lua string as an EDN string literal.
-- Quotes, backslashes, and every C0 control character are escaped, so a whole
-- buffer — tabs, CRLF, and stray control bytes included — survives the trip
-- through `edn/read-string` unchanged.
function M.edn_string(s)
  local out = s:gsub('[%z\1-\31\\"]', function(c) return ESC[c] or ("\\u%04x"):format(c:byte()) end)
  return '"' .. out .. '"'
end

--- Clojure `client/navigate` form: one `%s` slot for the EDN payload map.
-- Kept as a single balanced-paren template (filled via `:format`) so the form
-- stays inspectable instead of split across `..` concats.
local NAVIGATE_FORM = [[(do (require 'clara.explorer.server.editor.client)
     (clara.explorer.server.editor.client/navigate {%s}))]]

--- EDN `NavigateInput` map: one `%s` slot for the space-joined entries.
local NAVIGATE_INPUT_TEMPLATE = "{%s}"

--- Space-joined EDN entries for a navigate payload
-- `{production, side, caller_ns, token, ns_form}` (mirrors `editor/emacs/clara-explorer.el`'s
-- `clara-explorer--navigate-code`).
local function navigate_entries(payload)
  local parts = {}
  if payload.production then parts[#parts + 1] = (":production %s"):format(M.edn_string(payload.production)) end
  if payload.side then parts[#parts + 1] = (":side :%s"):format(payload.side) end
  if payload.caller_ns then parts[#parts + 1] = (":caller-ns %s"):format(M.edn_string(payload.caller_ns)) end
  if payload.ns_form then parts[#parts + 1] = (":ns-form %s"):format(M.edn_string(payload.ns_form)) end
  parts[#parts + 1] = (":token %s"):format(M.edn_string(payload.token))
  return table.concat(parts, " ")
end

--- Build the Clojure `client/navigate` form for a payload
-- `{production, side, caller_ns, token}` (mirrors `editor/emacs/clara-explorer.el`'s
-- `clara-explorer--navigate-code`).
function M.navigate_code(payload) return NAVIGATE_FORM:format(navigate_entries(payload)) end

--- Build the EDN `NavigateInput` map for a payload — the same keys as
-- `navigate_code`, but a plain EDN map (the bb transport reads EDN, not a form).
function M.navigate_input(payload) return NAVIGATE_INPUT_TEMPLATE:format(navigate_entries(payload)) end

-- ---------------------------------------------------------------------------
-- Fact type provenance transport

--- One EDN map entry, omitted entirely when VALUE is nil (EDN has no null value
-- to send, and the contract's optional keys are absent rather than nil).
local function kv(key, value)
  if value == nil then return nil end
  return (":%s %s"):format(key, value)
end

--- Space-joined non-nil EDN entries.  Varargs, not a table: a table literal
-- with a nil in it stops `ipairs` at the first gap, silently dropping every
-- entry after an omitted key.
local function join_entries(...)
  local kept = {}
  for i = 1, select("#", ...) do
    local part = select(i, ...)
    if part then kept[#kept + 1] = part end
  end
  return table.concat(kept, " ")
end

--- EDN vector of production names, for `:ancestors`.
local function ancestors_entry(ancestors)
  local items = {}
  for i, name in ipairs(ancestors or {}) do
    items[i] = M.edn_string(name)
  end
  return "[" .. table.concat(items, " ") .. "]"
end

--- `:depth` is a non-negative integer or the keyword `:full`.
local function depth_entry(depth)
  if depth == "full" then return ":full" end
  return tostring(math.max(math.floor(depth or 0), 0))
end

--- The `NavigateInput` map nested in a cursor node, with the structural side.
local function cursor_input_entry(input)
  return "{"
    .. join_entries(
      kv("production", input.production and M.edn_string(input.production)),
      kv("side", input.side and (":" .. input.side)),
      kv("caller-ns", input.caller_ns and M.edn_string(input.caller_ns)),
      kv("ns-form", input.ns_form and M.edn_string(input.ns_form)),
      kv("token", input.token and M.edn_string(input.token))
    )
    .. "}"
end

--- The `:node` map of a provenance input: a cursor (root call) or a production
-- (a `<Tab>` expansion).
local function provenance_node_entry(node)
  if node.kind == "production" then
    return "{" .. join_entries(kv("kind", ":production"), kv("name", M.edn_string(node.name))) .. "}"
  end
  return "{" .. join_entries(kv("kind", ":cursor"), kv("input", cursor_input_entry(node.input or {}))) .. "}"
end

--- Build the EDN `FactTypeProvenanceInput` map for a payload
-- `{node, direction, depth, ancestors}`.  `payload.node.input.side` is the
-- *structural* side the cursor sits on, never the traversal direction — that is
-- `payload.direction` and nothing else.  `depth` is an integer or "full".
function M.provenance_input(payload)
  return "{"
    .. join_entries(
      kv("node", provenance_node_entry(payload.node)),
      kv("direction", ":" .. payload.direction),
      kv("depth", depth_entry(payload.depth)),
      kv("ancestors", ancestors_entry(payload.ancestors))
    )
    .. "}"
end

--- Clojure `client/fact-type-provenance` form: one `%s` slot for the EDN input.
local PROVENANCE_FORM = [[(do (require 'clara.explorer.server.editor.client)
     (clara.explorer.server.editor.client/fact-type-provenance %s))]]

--- Build the nREPL form for a provenance input payload.
function M.provenance_code(payload) return PROVENANCE_FORM:format(M.provenance_input(payload)) end

--- Directory of this module file, for locating the resolve template.
local this_dir = (debug.getinfo(1, "S").source:sub(2):match("^(.*/)") or "./")

--- Canonical resolve-form template text.
-- Read once at load; a missing file fails fast.
local resolve_template = (function()
  local template_path = this_dir .. "editor-resolve-form.clj"
  local fh = io.open(template_path, "r")
  if not fh then error("clara-explorer: resolve template not found at " .. template_path) end
  local text = fh:read("*a")
  fh:close()
  return text
end)()

--- Build the self-contained resolve form for CALLER_NS and TOKEN.
function M.resolve_code(caller_ns, token)
  return resolve_template:format(M.edn_string(caller_ns or ""), M.edn_string(token))
end

--- Resolve TOKEN via one eval; call `opts.on_resolved(fq_or_nil)`. Any
-- transport or decode failure resolves to nil so the caller falls back to
-- the raw token. `opts` carries `caller_ns`, `token`, `bufnr`, `win`.
function M.resolve_token(opts)
  if not opts or not opts.token then
    if opts and opts.on_resolved then opts.on_resolved(nil) end
    return
  end
  M.debug_log("resolve-token caller-ns=" .. tostring(opts.caller_ns) .. " token=" .. tostring(opts.token))
  M.eval_edn({
    code = M.resolve_code(opts.caller_ns, opts.token),
    bufnr = opts.bufnr,
    win = opts.win,
    origin_bufnr = opts.bufnr,
    passive = true,
    on_value = function(value)
      local ok, decoded = pcall(edn.decode, value)
      if ok and type(decoded) == "string" then
        M.debug_log("resolve-token -> fq " .. tostring(decoded))
        opts.on_resolved(decoded)
      else
        M.debug_log("resolve-token -> nil (value=" .. tostring(value) .. " ok=" .. tostring(ok) .. ")")
        opts.on_resolved(nil)
      end
    end,
    on_error = function()
      M.debug_log("resolve-token -> error")
      opts.on_resolved(nil)
    end,
  })
end

--- Concise summary of an nREPL stack-trace string (head + `Caused by:` line).
function M.err_summary(err)
  if type(err) ~= "string" or err == "" then return "" end
  local lines = {}
  for line in err:gmatch("[^\n]+") do
    lines[#lines + 1] = line
  end
  local head = lines[1] or ""
  local cause
  for _, line in ipairs(lines) do
    if line:match("^Caused by:") then
      cause = line
      break
    end
  end
  if cause then return head .. " | " .. cause end
  return head
end

--- Last full nREPL error (code + err + ex), surfaced by `:ClaraExplorerLastError`.
M.last_error = nil

local function conjure_log()
  local ok, log = pcall(require, "conjure.log")
  if ok and log and log.append then return log end
  return nil
end

--- Record the full nREPL error and append it to the Conjure log buffer.
-- Conjure's `eval-str` skips its own `display-result` when a `cb` is passed,
-- so without this the full stack trace never reaches the log. `cb` is called
-- with the raw nREPL response and the error is surfaced here.
function M.record_error(e)
  M.last_error = e
  local log = conjure_log()
  if not log then return end
  local lines = { "; (err) " .. (e.ex or "eval failed") }
  if e.err and e.err ~= "" then
    for _, l in ipairs(vim.split(e.err, "\n")) do
      lines[#lines + 1] = "; (err) " .. l
    end
  end
  local ok, append_err = pcall(log.append, lines, { ["break?"] = true })
  if not ok then
    vim.schedule(
      function()
        vim.notify("clara-explorer: failed to append to Conjure log: " .. tostring(append_err), vim.log.levels.WARN)
      end
    )
  end
end

--- Open (or reuse) a named scratch buffer with LINES in a split.
function M.show_scratch(name, lines, filetype)
  local existing = vim.fn.bufnr(name)
  local buf = existing ~= -1 and existing or vim.api.nvim_create_buf(false, true)
  if existing == -1 then vim.api.nvim_buf_set_name(buf, name) end
  vim.api.nvim_set_option_value("modifiable", true, { buf = buf })
  vim.api.nvim_buf_set_lines(buf, 0, -1, false, lines)
  vim.api.nvim_set_option_value("buftype", "nofile", { buf = buf })
  vim.api.nvim_set_option_value("filetype", filetype or "", { buf = buf })
  vim.api.nvim_set_option_value("modifiable", false, { buf = buf })
  vim.cmd("sbuffer " .. buf)
end

--- Debug tracing. When `g:clara_explorer_debug` is set, `debug_log` appends a
-- line to the `clara-explorer://debug-log` scratch buffer — a persistent,
-- non-truncated window (unlike `vim.notify`), mirroring Emacs'
-- `clara-explorer-debug` + `clara-explorer--log` (which writes to *Messages*).
function M.debug_enabled() return vim.g.clara_explorer_debug == true or vim.g.clara_explorer_debug == 1 end

local function debug_buf()
  local name = "clara-explorer://debug-log"
  local existing = vim.fn.bufnr(name)
  local buf = existing ~= -1 and existing or vim.api.nvim_create_buf(false, true)
  if existing == -1 then vim.api.nvim_buf_set_name(buf, name) end
  vim.api.nvim_set_option_value("buftype", "nofile", { buf = buf })
  vim.api.nvim_set_option_value("filetype", "clojure", { buf = buf })
  return buf
end

function M.debug_log(...)
  if not M.debug_enabled() then return end
  local parts = {}
  for _, v in ipairs({ ... }) do
    parts[#parts + 1] = (type(v) == "string") and v or vim.inspect(v)
  end
  local text = ";; " .. table.concat(parts, " ")
  -- Values often carry newlines (bb stdout, the resolve form, stacked errors),
  -- and `nvim_buf_set_lines` refuses a line containing one — split first.
  local lines = vim.split(text, "\n")
  -- The nREPL/`vim.system` callbacks that call this run in a LibUV fast-event
  -- context where buffer APIs are forbidden, so defer to the main loop.
  vim.schedule(function()
    local buf = debug_buf()
    vim.api.nvim_set_option_value("modifiable", true, { buf = buf })
    vim.api.nvim_buf_set_lines(buf, -1, -1, false, lines)
    vim.api.nvim_set_option_value("modifiable", false, { buf = buf })
  end)
end

--- Open the debug log buffer in a split.
function M.show_debug_log() vim.cmd("sbuffer " .. debug_buf()) end

--- Toggle `g:clara_explorer_debug` and report the new state.
function M.toggle_debug()
  vim.g.clara_explorer_debug = not M.debug_enabled()
  vim.notify(
    "clara-explorer: debug logging "
      .. (M.debug_enabled() and "enabled — run :ClaraExplorerDebugLog to view" or "disabled"),
    vim.log.levels.INFO
  )
end

--- Open the last full nREPL error (stack trace + code) in a scratch buffer.
function M.show_last_error()
  local e = M.last_error
  if not e then
    vim.notify("clara-explorer: no last error", vim.log.levels.INFO)
    return
  end
  local lines = { ";; clara-explorer last nREPL error", ";; " .. (e.ex or "eval failed"), "" }
  if e.err and e.err ~= "" then
    for _, l in ipairs(vim.split(e.err, "\n")) do
      lines[#lines + 1] = l
    end
    lines[#lines + 1] = ""
  end
  lines[#lines + 1] = ";; --- code ---"
  if e.code and e.code ~= "" then
    for _, l in ipairs(vim.split(e.code, "\n")) do
      lines[#lines + 1] = l
    end
  end
  M.show_scratch("clara-explorer://last-error", lines, "clojure")
end

--- Eval `opts.code` over Conjure; on a value call `opts.on_value(value, bufnr, win)`;
-- on an nREPL error call `opts.on_error(summary, bufnr, win)`.  `bufnr`/`win`
-- are captured at call time (the eval is async).
--
-- `opts.origin_bufnr` is the buffer whose REPL should answer.  Conjure resolves
-- its client from the current buffer and *throws* when that buffer's file type
-- has no client — a `nofile` view like the provenance tree has none — so the
-- eval runs with the origin buffer current, the Lua counterpart of Emacs's
-- `clara-explorer--call-with-repl`.  A synchronous throw (no client, a
-- malformed form) is routed to `on_error` rather than escaping as an `E5108`.
--
-- `opts.passive` forwards Conjure's `passive?` flag: the eval still delivers
-- its value through `on-result`/`cb`, but Conjure skips the request preview, so
-- it never pops the log HUD. Every clara-explorer eval is passive — the result
-- is surfaced via `vim.notify`/the picker/the jump path instead.
--
-- `opts.redact` is for a source-bearing request: the code holds a whole buffer,
-- so no failure path keeps or shows it (or the nREPL stack trace, which can
-- quote the form). The error names the exception class only; the operation's
-- own `:invalid-cursor` / `:unreadable-source` arrive as values, not exceptions.
function M.eval_edn(opts)
  local eval = eval_module()
  local bufnr = opts.bufnr or vim.api.nvim_get_current_buf()
  local win = opts.win or vim.api.nvim_get_current_win()
  if not eval then
    if opts.on_error then opts.on_error("clara-explorer: conjure.eval unavailable", bufnr, win) end
    return
  end

  local settled = false
  local function finish(fn, ...)
    if settled then return end
    settled = true
    fn(...)
  end

  local function run()
    eval["eval-str"]({
      code = opts.code,
      origin = "clara-explorer",
      ["passive?"] = opts.passive,
      ["on-result"] = function(value)
        finish(opts.on_value or function() end, value, bufnr, win)
      end,
      cb = function(resp)
        if settled then return end
        local err = resp.err
        local ex = resp.ex or resp["root-ex"]
        local eval_error = resp.status and resp.status["eval-error"]
        -- nREPL delivers stderr/stdout as separate messages (e.g. the INFO logs
        -- from `client/navigate`). Only a real exception (`ex` / `root-ex` / the
        -- `eval-error` status) is a navigation failure; plain `err` without an
        -- exception is just logging and must not swallow the value that follows.
        local failed = (ex and ex ~= "") or eval_error
        if not failed then return end
        if opts.redact then
          M.record_error({
            code = ";; source-bearing request redacted",
            err = ";; nREPL error details redacted (the request carries a whole buffer)",
            ex = ex or "eval failed",
            summary = "",
          })
          finish(
            opts.on_error or function() end,
            "clara-explorer: source request failed (" .. (ex or "eval failed") .. ")",
            bufnr,
            win
          )
          return
        end
        local summary = M.err_summary(err)
        M.record_error({ code = opts.code, err = err or "", ex = ex or "eval failed", summary = summary })
        finish(
          opts.on_error or function() end,
          "clara-explorer: "
            .. (ex or "eval failed")
            .. (summary ~= "" and (" — " .. summary) or "")
            .. " (see :ClaraExplorerLastError)",
          bufnr,
          win
        )
      end,
    })
  end

  local origin = opts.origin_bufnr
  local current = vim.api.nvim_get_current_buf()
  local ok, thrown = pcall(function()
    if origin and origin ~= current and vim.api.nvim_buf_is_valid(origin) then
      vim.api.nvim_buf_call(origin, run)
    else
      run()
    end
  end)
  if not ok then
    if not opts.redact then M.debug_log("eval-edn threw: " .. tostring(thrown)) end
    if opts.redact then
      M.record_error({
        code = ";; source-bearing request redacted",
        err = ";; error details redacted (the request carries a whole buffer)",
        ex = "eval could not run",
        summary = "",
      })
      finish(opts.on_error or function() end, "clara-explorer: source request could not run", bufnr, win)
    else
      M.record_error({
        code = opts.code,
        err = tostring(thrown),
        ex = "eval could not run",
        summary = tostring(thrown),
      })
      finish(opts.on_error or function() end, "clara-explorer: " .. tostring(thrown), bufnr, win)
    end
  end
end

--- babashka transport — shell out to `bb editor-client.bb` over the
-- persisted artifacts instead of evaling over Conjure.

--- The configured transport: `"auto"` (default), `"nrepl"`, or `"bb"`.
function M.transport() return vim.g.clara_explorer_transport or "auto" end

--- Cached result of the last explorer-server availability probe. Synchronous
-- callers (e.g. `effective_transport`) read this; async callers go through
-- `with_transport`, which probes fresh.
M.server_available_cache = nil

--- Probe the connected session for a running explorer system. Calls
-- `cb(true)` / `cb(false)`; a missing explorer classpath (or any probe error)
-- resolves to false. Updates `server_available_cache`.  `opts.origin_bufnr` is
-- the buffer whose REPL answers (see `eval_edn`) — required whenever the probe
-- is issued from a buffer that has no Conjure client of its own, such as the
-- provenance view.
function M.server_available(cb, opts)
  M.debug_log("server-available probe")
  M.eval_edn({
    code = "(try (some? ((requiring-resolve 'clara.explorer.server.editor.client/get-current-system))) (catch Throwable _ false))",
    origin_bufnr = opts and opts.origin_bufnr,
    passive = true,
    on_value = function(value)
      local ok, decoded = pcall(edn.decode, value)
      local available = ok and decoded == true
      M.debug_log("server-available -> " .. tostring(available) .. " (value=" .. tostring(value) .. ")")
      M.server_available_cache = available
      cb(available)
    end,
    on_error = function()
      M.debug_log("server-available -> false (error)")
      M.server_available_cache = false
      cb(false)
    end,
  })
end

--- Resolve the effective transport for this call and invoke `cb(transport)`.
-- Explicit modes resolve synchronously; `"auto"` probes the connected session,
-- passing `opts.origin_bufnr` on so the probe can run from any buffer.
--
-- With no session, `"auto"` resolves to bb without probing: Conjure silently
-- drops an eval when nothing is connected, so the probe callback would never
-- fire and the command would hang. An explicit `"nrepl"` still resolves to
-- `"nrepl"`; `require_transport` is what refuses it.
function M.with_transport(cb, opts)
  local t = M.transport()
  if not M.connected() then
    cb(t == "auto" and "bb" or t)
    return
  end
  if t ~= "auto" then
    cb(t)
    return
  end
  M.server_available(function(available) cb(available and "nrepl" or "bb") end, opts)
end

--- Whether a command can run over TRANSPORT right now, notifying when it cannot.
-- The bb transport reads persisted artifacts and needs no session; nREPL needs a
-- connected one. Every command entry point gates on this, so the offline rule
-- lives in one place.
function M.require_transport(transport)
  if transport == "nrepl" and not M.connected() then
    vim.notify(
      "Not connected to a Conjure Clojure REPL (transport is nrepl; use auto or bb to navigate without one)",
      vim.log.levels.WARN
    )
    return false
  end
  return true
end

--- Synchronous best-effort effective transport: explicit modes, or the last probe
-- result for `"auto"` while a session is still connected (default `"bb"`).
-- The probe cache outlives a disconnect, so it only counts with a live session;
-- otherwise a view opened before the connection dropped would refuse to fall
-- back to bb.
function M.effective_transport()
  local t = M.transport()
  if t == "auto" then return (M.connected() and M.server_available_cache == true) and "nrepl" or "bb" end
  return t
end

--- True when navigation uses the babashka transport.
function M.bb_transport_p() return M.effective_transport() == "bb" end

--- Registry root for the bb transport: `g:clara_explorer_registry_root` when
-- set, else `CLARA_RULES_EXPLORER_REGISTRY`; expanded to an absolute path.
function M.registry_root()
  local root = vim.g.clara_explorer_registry_root
  if not root or root == "" then root = vim.env.CLARA_RULES_EXPLORER_REGISTRY end
  if not root or root == "" then return nil end
  return vim.fn.fnamemodify(root, ":p")
end

--- Path to `editor-client.bb`: `g:clara_explorer_bb_script` when set, else the
-- repo symlink beside this module.
function M.bb_script()
  local script = vim.g.clara_explorer_bb_script
  if script and script ~= "" then return script end
  return vim.fn.fnamemodify(this_dir .. "editor-client.bb", ":p")
end

--- `{key=…, entry=…}` maps for every unit under ROOT, sorted by key. `key` is
-- the display unit-key (`repo` or `repo@variant path`); `entry` the serialized
-- `UnitRef` EDN for a `:units` selection entry, ready to splice into either
-- the bb client or a running server's `:registry` config. Discovery and EDN
-- serialization live in `bb editor-client.bb --list-units` — the one place
-- that knows the registry layout — so this function only runs the subprocess
-- and decodes the EDN vector it prints. Mirrors
-- `editor/emacs/clara-explorer.el`'s `clara-explorer--bb-list-unit-repos`.
function M.bb_list_unit_repos(root)
  local script = M.bb_script()
  if vim.fn.filereadable(script) ~= 1 then
    vim.notify("clara-explorer: editor-client.bb not found at " .. script, vim.log.levels.ERROR)
    return {}
  end
  local out = vim.system({ "bb", script, "--list-units", root }, { text = true }):wait()
  if out.code ~= 0 then
    local msg
    if out.code then
      msg = "clara-explorer: bb list-units failed (exit " .. out.code .. ")"
    else
      msg = "clara-explorer: bb list-units failed (terminated by signal " .. tostring(out.signal) .. ")"
    end
    local details = vim.trim((out.stderr or "") .. (out.stdout or ""))
    if details ~= "" then msg = msg .. ": " .. details end
    vim.notify(msg, vim.log.levels.ERROR)
    return {}
  end
  local repos, err = edn.decode(out.stdout or "")
  if err then
    vim.notify("clara-explorer: bb list-units returned invalid EDN: " .. err, vim.log.levels.ERROR)
    return {}
  end
  if type(repos) ~= "table" then
    vim.notify("clara-explorer: bb list-units returned " .. type(repos) .. ", expected a vector", vim.log.levels.ERROR)
    return {}
  end
  if repos.error then
    vim.notify("clara-explorer: " .. repos.error, vim.log.levels.ERROR)
    return {}
  end
  return repos
end

--- Prompt for a single-unit registry selection under the registry root.
-- Calls `cb(selection_edn)` with the EDN map string, or `cb(nil)` when
-- cancelled/absent. Mirrors `editor/emacs/clara-explorer.el`'s
-- `clara-explorer--bb-prompt-selection`.
function M.bb_prompt_selection(cb)
  local root = M.registry_root()
  if not root or vim.fn.isdirectory(root) ~= 1 then
    vim.notify(
      "clara-explorer: set CLARA_RULES_EXPLORER_REGISTRY (or g:clara_explorer_registry_root) to a registry root",
      vim.log.levels.ERROR
    )
    cb(nil)
    return
  end
  local repos = M.bb_list_unit_repos(root)
  if #repos == 0 then
    vim.notify("clara-explorer: no units (rules-inspect-manifest.edn) found under " .. root, vim.log.levels.ERROR)
    cb(nil)
    return
  end
  local keys = {}
  for _, repo in ipairs(repos) do
    keys[#keys + 1] = repo.key
  end
  vim.ui.select(keys, { prompt = "Unit (under " .. root .. "): " }, function(unit_key)
    if not unit_key then
      cb(nil)
      return
    end
    local entry
    for _, repo in ipairs(repos) do
      if repo.key == unit_key then entry = repo.entry end
    end
    cb(string.format("{:root %s :units [%s]}", M.edn_string(root), entry))
  end)
end

M.bb_selection_cache = nil

--- The cached bb registry-selection EDN, prompting once when unset.
function M.bb_selection(cb)
  if M.bb_selection_cache then
    cb(M.bb_selection_cache)
    return
  end
  M.bb_prompt_selection(function(sel)
    if sel then M.bb_selection_cache = sel end
    cb(sel)
  end)
end

--- Re-prompt for the bb transport's registry unit (clears the cache).
function M.bb_select_unit(cb)
  M.bb_selection_cache = nil
  M.bb_selection(cb)
end

--- Run `bb editor-client.bb [FLAG] SELECTION INPUT` and call `cb(result, err)`
-- with the decoded EDN result (or `cb(nil, err)` on transport/EDN failure).
-- `opts.flag` selects the operation (`--provenance`); navigate passes nothing.
-- Mirrors `editor/emacs/clara-explorer.el`'s `clara-explorer--bb-eval`.
function M.bb_eval(selection_edn, input_edn, cb, opts)
  local script = M.bb_script()
  M.debug_log("bb-eval script=" .. script)
  M.debug_log("bb-eval selection=" .. selection_edn)
  M.debug_log("bb-eval input=" .. input_edn)
  if vim.fn.filereadable(script) ~= 1 then
    cb(nil, "clara-explorer: editor-client.bb not found at " .. script)
    return
  end
  local function on_exit(out)
    vim.schedule(function()
      M.debug_log(
        "bb-eval exit="
          .. tostring(out.code)
          .. " stdout="
          .. tostring(out.stdout)
          .. " stderr="
          .. tostring(out.stderr)
      )
      if out.code ~= 0 then
        local msg
        if out.code then
          msg = "clara-explorer: bb transport failed (exit " .. out.code .. ")"
        else
          msg = "clara-explorer: bb transport failed (terminated by signal " .. tostring(out.signal) .. ")"
        end
        local details = vim.trim((out.stderr or "") .. (out.stdout or ""))
        if details ~= "" then msg = msg .. ": " .. details end
        cb(nil, msg)
        return
      end
      local result, err = edn.decode(out.stdout or "")
      if err then
        cb(nil, "clara-explorer: bb transport returned invalid EDN: " .. err)
        return
      end
      cb(result, nil)
    end)
  end
  local argv = { "bb", script }
  if opts and opts.flag then argv[#argv + 1] = opts.flag end
  argv[#argv + 1] = selection_edn
  argv[#argv + 1] = input_edn
  local ok, spawn_err = pcall(vim.system, argv, { text = true }, on_exit)
  if not ok then cb(nil, "clara-explorer: bb not found (" .. tostring(spawn_err) .. ")") end
end

-- ---------------------------------------------------------------------------
-- Shared source context (structure and cursor)

--- The built-in production macros: unqualified macro name -> `"rule"` | `"query"`.
local DEFAULT_PRODUCTION_MACROS = { defrule = "rule", defquery = "query" }

--- The configured production macros: unqualified name -> `"rule"` | `"query"`.
-- `g:clara_explorer_production_macros` replaces the defaults entirely, so a
-- project whose rules are built by `defdata`/`rule` sets its own list. The
-- variable is read per call, so a change applies without reloading the plugin.
-- Entries whose value is neither kind are dropped rather than guessed.
function M.production_macros()
  local configured = vim.g.clara_explorer_production_macros
  if configured == nil then return DEFAULT_PRODUCTION_MACROS end
  local macros = {}
  for name, kind in pairs(configured) do
    if type(name) == "string" and (kind == "rule" or kind == "query") then macros[name] = kind end
  end
  return macros
end

--- Convert a 0-based UTF-8 byte column on LINE_TEXT to a 1-based Unicode
-- code-point column (`charidx(..., true)` counts composing characters as
-- separate code points, matching the shared navigation-context contract).
function M.byte_col_to_column(line_text, byte_col)
  if type(line_text) ~= "string" or type(byte_col) ~= "number" or byte_col < 0 then return nil end
  local idx = vim.fn.charidx(line_text, byte_col, true)
  if idx < 0 then return nil end
  return idx + 1
end

--- Convert a 1-based Unicode code-point column on LINE_TEXT to a 0-based UTF-8
-- byte column (`byteidxcomp` counts composing characters as separate code
-- points, the inverse of `byte_col_to_column`).
function M.column_to_byte_col(line_text, column)
  if type(line_text) ~= "string" or type(column) ~= "number" or column < 1 then return nil end
  local idx = vim.fn.byteidxcomp(line_text, column - 1)
  if idx < 0 then return nil end
  return idx
end

--- Snapshot BUFNR's whole current text (unsaved edits included) and convert
-- the native cursor (1-based LINE, 0-based byte BYTE_COL, as
-- `nvim_win_get_cursor` returns) to `{source, line, column}`.
function M.buffer_snapshot(bufnr, line, byte_col)
  local lines = vim.api.nvim_buf_get_lines(bufnr, 0, -1, false)
  local line_text = lines[line]
  local column = line_text and M.byte_col_to_column(line_text, byte_col) or 0
  return {
    source = table.concat(lines, "\n"),
    line = line,
    column = column,
  }
end

local NAVIGATION_CONTEXT_ERRORS = {
  ["invalid-cursor"] = "clara-explorer: cursor position is outside the buffer",
  ["unreadable-source"] = "clara-explorer: buffer source could not be read",
  ["navigation-context-failed"] = "clara-explorer: navigation-context failed",
}

--- Human message for a shared navigation-context `:error` code.
function M.navigation_context_error_message(code)
  return NAVIGATION_CONTEXT_ERRORS[code] or ("clara-explorer: navigation-context error (" .. tostring(code) .. ")")
end

local PRODUCTION_POSITION_ERRORS = {
  ["not-found"] = "clara-explorer: production not found",
  ["unreadable-source"] = "clara-explorer: buffer source could not be read",
  ["production-position-failed"] = "clara-explorer: production-position failed",
}

--- Human message for a shared production-position `:error` code.
function M.production_position_error_message(code)
  return PRODUCTION_POSITION_ERRORS[code] or ("clara-explorer: production-position error (" .. tostring(code) .. ")")
end

--- Serialize a production-macro table (`{defrule = "rule"}`) as the EDN map
-- `{"defrule" :rule}` the shared editor operations take. Keys are
-- sorted so the request is deterministic.
function M.production_macros_edn(macros)
  local names = {}
  for name in pairs(macros or {}) do
    names[#names + 1] = name
  end
  table.sort(names)
  local parts = {}
  for _, name in ipairs(names) do
    parts[#parts + 1] = M.edn_string(name) .. " :" .. macros[name]
  end
  return "{" .. table.concat(parts, " ") .. "}"
end

--- EDN request for shared navigation-context over SOURCE at LINE/COLUMN.
-- SOURCE is the whole current buffer text (unsaved edits included); LINE and
-- COLUMN are the contract's 1-based line and Unicode code-point column. The
-- production-macro table is request data supplied by the caller.
function M.navigation_context_request(source, line, column, macros)
  return table.concat({
    "{:source ",
    M.edn_string(source),
    " :cursor {:line ",
    tostring(math.floor(line)),
    " :column ",
    tostring(math.floor(column)),
    "} :production-macros ",
    M.production_macros_edn(macros),
    "}",
  })
end

--- Clojure form that answers a navigation-context request over nREPL.
local NAVIGATION_CONTEXT_FORM = [[((requiring-resolve 'clara.explorer.server.editor.client/navigation-context) %s)]]

--- Clojure form that answers a production-position request over nREPL.
local PRODUCTION_POSITION_FORM = [[((requiring-resolve 'clara.explorer.server.editor.client/production-position) %s)]]

--- Clojure form that answers a locate-production request over nREPL.
local LOCATE_PRODUCTION_FORM = [[((requiring-resolve 'clara.explorer.server.editor.client/locate-production) %s)]]

--- Largest UTF-8 byte size of one source literal sent over nREPL.
-- The JVM class-file constant pool caps a modified-UTF-8 string at 65535 bytes
-- and the compiler rejects a larger literal, which a 10K-line buffer is. 30000
-- leaves room for the two ways modified UTF-8 grows: NUL doubles, and an
-- astral character goes from 4 to 6 bytes.
local SOURCE_CHUNK_BYTES = 30000

--- Split SOURCE into character-aligned chunks within the nREPL literal limit.
-- A chunk boundary never splits a character; each chunk's UTF-8 byte length is
-- at most SOURCE_CHUNK_BYTES.
function M.source_chunks(source)
  local chunks = {}
  local start = 1
  while start <= #source do
    local finish = math.min(#source, start + SOURCE_CHUNK_BYTES - 1)
    local following = source:byte(finish + 1)
    -- If the next byte is a UTF-8 continuation, the candidate ends inside a
    -- code point. Back up to before its lead byte. This is a linear byte walk,
    -- handles NUL, and avoids strchars/strcharpart rescanning the prefix.
    while following and following >= 0x80 and following <= 0xBF do
      finish = finish - 1
      following = source:byte(finish + 1)
    end
    chunks[#chunks + 1] = source:sub(start, finish)
    start = finish + 1
  end
  return chunks
end

--- Clojure `(str ...)` expression of bounded literals reconstructing SOURCE.
local function source_str_expr(source)
  local literals = {}
  for _, chunk in ipairs(M.source_chunks(source)) do
    literals[#literals + 1] = M.edn_string(chunk)
  end
  return "(str " .. table.concat(literals, " ") .. ")"
end

--- Build the nREPL form for a navigation-context request over SOURCE.
-- SOURCE is a `(str chunk ...)' of bounded literals, not one literal: a
-- 10K-line buffer exceeds the JVM's class-file string-constant limit and a
-- single large literal fails to compile.
function M.navigation_context_code(source, line, column, macros)
  local request = table.concat({
    "{:source ",
    source_str_expr(source),
    " :cursor {:line ",
    tostring(math.floor(line)),
    " :column ",
    tostring(math.floor(column)),
    "} :production-macros ",
    M.production_macros_edn(macros),
    "}",
  })
  return NAVIGATION_CONTEXT_FORM:format(request)
end

--- EDN request for shared production-position lookup over SOURCE.
-- SOURCE is the whole current buffer or displayed file text; PRODUCTION is the
-- target production name; MACROS is the configured production-macro table.
function M.production_position_request(source, production, macros)
  return table.concat({
    "{:source ",
    M.edn_string(source),
    " :production ",
    M.edn_string(production),
    " :production-macros ",
    M.production_macros_edn(macros),
    "}",
  })
end

--- Build the nREPL form for a production-position request over SOURCE.
function M.production_position_code(source, production, macros)
  local request = table.concat({
    "{:source ",
    source_str_expr(source),
    " :production ",
    M.edn_string(production),
    " :production-macros ",
    M.production_macros_edn(macros),
    "}",
  })
  return PRODUCTION_POSITION_FORM:format(request)
end

--- Run `bb editor-client.bb FLAG` with REQUEST_EDN on stdin and decode stdout.
-- Used by source-bearing operations (`--navigation-context`, `--production-position`)
-- so buffer text never enters argv or debug logs.
local function bb_run_stdin(flag, label, request_edn, cb)
  local script = M.bb_script()
  M.debug_log("bb-" .. label .. " script=" .. script)
  M.debug_log("bb-" .. label .. " request-bytes=" .. #request_edn)
  if vim.fn.filereadable(script) ~= 1 then
    cb(nil, "clara-explorer: editor-client.bb not found at " .. script)
    return
  end
  local function on_exit(out)
    vim.schedule(function()
      M.debug_log(
        "bb-"
          .. label
          .. " exit="
          .. tostring(out.code)
          .. " stdout-bytes="
          .. #(out.stdout or "")
          .. " stderr="
          .. tostring(out.stderr)
      )
      if out.code ~= 0 then
        local msg
        if out.code then
          msg = "clara-explorer: bb " .. label .. " failed (exit " .. out.code .. ")"
        else
          msg = "clara-explorer: bb " .. label .. " failed (terminated by signal " .. tostring(out.signal) .. ")"
        end
        local details = vim.trim(out.stderr or "")
        if details ~= "" then msg = msg .. ": " .. details end
        cb(nil, msg)
        return
      end
      local result, err = edn.decode(out.stdout or "")
      if err then
        cb(nil, "clara-explorer: bb " .. label .. " returned invalid EDN: " .. err)
        return
      end
      cb(result, nil)
    end)
  end
  local ok, spawn_err = pcall(vim.system, { "bb", script, flag }, { text = true, stdin = request_edn }, on_exit)
  if not ok then cb(nil, "clara-explorer: bb not found (" .. tostring(spawn_err) .. ")") end
end

--- Answer REQUEST_EDN through `bb editor-client.bb --navigation-context`.
-- The request is the whole buffer, so it goes to the subprocess on stdin —
-- never argv, which has OS limits and is visible in the process list. Debug
-- tracing records sizes and the exit status only, never the request or the
-- response's `:ns-form`.
function M.bb_navigation_context(request_edn, cb)
  bb_run_stdin("--navigation-context", "navigation-context", request_edn, cb)
end

--- Answer REQUEST_EDN through `bb editor-client.bb --production-position`.
-- Passes the source-bearing request on stdin and redacts it from debug output.
function M.bb_production_position(request_edn, cb)
  bb_run_stdin("--production-position", "production-position", request_edn, cb)
end

local function edn_string_vector(items)
  local parts = {}
  for i, item in ipairs(items or {}) do
    parts[i] = M.edn_string(item)
  end
  return "[" .. table.concat(parts, " ") .. "]"
end

local function normalize_root_path(root)
  local norm = vim.fs.normalize(root)
  if #norm > 1 then norm = norm:gsub("/+$", "") end
  return norm
end

--- EDN request for shared source-root lookup across ROOTS for NS / PRODUCTION.
-- SKIP_DIRECTORIES is nil to use the backend's defaults, or a table (possibly
-- empty `{}` to skip only dot-directories).
function M.locate_production_request(roots, ns, production, macros, skip_directories)
  local normalized = {}
  for i, root in ipairs(roots or {}) do
    normalized[i] = normalize_root_path(root)
  end
  return "{"
    .. join_entries(
      kv("roots", edn_string_vector(normalized)),
      kv("ns", ns and M.edn_string(ns)),
      kv("production", production and M.edn_string(production)),
      kv("production-macros", macros and M.production_macros_edn(macros)),
      kv("skip-directories", type(skip_directories) == "table" and edn_string_vector(skip_directories) or nil)
    )
    .. "}"
end

--- Build the nREPL form for a locate-production request across ROOTS.
function M.locate_production_code(roots, ns, production, macros, skip_directories)
  return LOCATE_PRODUCTION_FORM:format(M.locate_production_request(roots, ns, production, macros, skip_directories))
end

--- Answer REQUEST_EDN through `bb editor-client.bb --locate-production`.
function M.bb_locate_production(request_edn, cb)
  bb_run_stdin("--locate-production", "locate-production", request_edn, cb)
end

--- Answer the shared navigation context for SOURCE at LINE/COLUMN on TRANSPORT
-- (`"bb"`, the default, or `"nrepl"`). MACROS is the production-macro table.
-- `opts.origin_bufnr` is forwarded to the nREPL path; the bb path needs no
-- buffer. The source is a whole buffer, so neither path logs it: bb receives it
-- on stdin and nREPL as bounded literals.
-- Mirrors `editor/emacs/clara-explorer.el`'s `clara-explorer--navigation-context`.
function M.navigation_context_for_source(source, line, column, macros, cb, opts)
  opts = opts or {}
  if (opts.transport or "bb") == "bb" then
    M.bb_navigation_context(M.navigation_context_request(source, line, column, macros), cb)
    return
  end
  M.eval_edn({
    code = M.navigation_context_code(source, line, column, macros),
    origin_bufnr = opts.origin_bufnr,
    passive = true,
    redact = true,
    on_value = function(value)
      local result, err = edn.decode(value)
      if err then
        cb(nil, "clara-explorer: navigation-context returned invalid EDN: " .. err)
        return
      end
      cb(result, nil)
    end,
    on_error = function(msg) cb(nil, msg) end,
  })
end

--- Gather navigation context for BUFNR at (1-based LINE, 0-based byte BYTE_COL)
-- through the shared Clojure operation.
--
-- Snapshots the whole current buffer (unsaved edits included) and configured
-- production macros synchronously, resolves the transport once unless
-- `opts.transport` is given, and calls `cb(ctx, err, transport)`. On success,
-- `ctx` is `{production, kind, side, caller_ns, ns_form, token}`; `:caller-ns`
-- and `:ns-form` come from the buffer's own `ns` form even when a REPL is
-- connected. Debug tracing records only metadata, never source or `:ns-form`.
function M.navigation_context(bufnr, line, byte_col, cb, opts)
  opts = opts or {}
  local snapshot = M.buffer_snapshot(bufnr, line, byte_col)
  local macros = opts.macros or M.production_macros()
  local function query(transport)
    M.navigation_context_for_source(snapshot.source, snapshot.line, snapshot.column, macros, function(raw, err)
      if err then
        cb(nil, err, transport)
        return
      end
      if type(raw) ~= "table" then
        cb(nil, M.navigation_context_error_message("navigation-context-failed"), transport)
        return
      end
      if raw.error then
        cb(nil, M.navigation_context_error_message(raw.error), transport)
        return
      end
      local ctx = {
        production = raw.production,
        kind = raw.kind,
        side = raw.side,
        caller_ns = raw["caller-ns"],
        ns_form = raw["ns-form"],
        token = raw.token,
      }
      M.debug_log(
        "navigation-context transport="
          .. tostring(transport)
          .. " production="
          .. tostring(ctx.production)
          .. " kind="
          .. tostring(ctx.kind)
          .. " side="
          .. tostring(ctx.side)
          .. " caller-ns="
          .. tostring(ctx.caller_ns)
          .. " has-token="
          .. tostring(ctx.token ~= nil)
          .. " has-ns-form="
          .. tostring(ctx.ns_form ~= nil)
      )
      cb(ctx, nil, transport)
    end, { transport = transport, origin_bufnr = bufnr })
  end
  if opts.transport then
    query(opts.transport)
  else
    M.with_transport(query, { origin_bufnr = bufnr })
  end
end

--- Locate PRODUCTION's opening form in SOURCE through the shared Clojure
-- operation. Resolves the transport once unless `opts.transport` is given,
-- sends SOURCE via stdin (bb) or bounded literals (nREPL), and calls
-- `cb(pos, err, err_code)` where `pos` is `{line, column}` (1-based line and
-- 1-based Unicode code-point column). Never logs SOURCE.
function M.production_position(source, production, cb, opts)
  opts = opts or {}
  local macros = opts.macros or M.production_macros()
  local function handle(raw, err)
    if err then
      cb(nil, err, nil)
      return
    end
    if type(raw) ~= "table" then
      cb(nil, M.production_position_error_message("production-position-failed"), "production-position-failed")
      return
    end
    if raw.error then
      cb(nil, M.production_position_error_message(raw.error), raw.error)
      return
    end
    if type(raw.line) ~= "number" or type(raw.column) ~= "number" then
      cb(nil, M.production_position_error_message("production-position-failed"), "production-position-failed")
      return
    end
    M.debug_log(
      "production-position production="
        .. tostring(production)
        .. " line="
        .. tostring(raw.line)
        .. " column="
        .. tostring(raw.column)
    )
    cb({ line = raw.line, column = raw.column }, nil, nil)
  end
  local function query(transport)
    if transport == "bb" then
      M.bb_production_position(M.production_position_request(source, production, macros), handle)
      return
    end
    M.eval_edn({
      code = M.production_position_code(source, production, macros),
      origin_bufnr = opts.origin_bufnr,
      passive = true,
      redact = true,
      on_value = function(value)
        local result, err = edn.decode(value)
        if err then
          handle(nil, "clara-explorer: production-position returned invalid EDN: " .. err)
          return
        end
        handle(result, nil)
      end,
      on_error = function(msg) handle(nil, msg) end,
    })
  end
  if opts.transport then
    query(opts.transport)
  else
    M.with_transport(query, { origin_bufnr = opts.origin_bufnr })
  end
end

--- Locate PRODUCTION of NS under ROOTS through the shared Clojure operation.
-- Resolves the transport once unless `opts.transport` is given, and calls
-- `cb(found, err, err_code)` where `found` is `{file, line, column, position_error}`
-- on match, or `nil` when no file under ROOTS declares NS.
function M.locate_production(roots, ns, production, cb, opts)
  opts = opts or {}
  if not roots or #roots == 0 then
    cb(nil, nil, "not-found")
    return
  end
  local macros = opts.macros or M.production_macros()
  local skip = opts.skip_directories
  local function handle(raw, err)
    if err then
      cb(nil, err, nil)
      return
    end
    if type(raw) ~= "table" then
      cb(nil, "clara-explorer: locate-production failed", "locate-production-failed")
      return
    end
    if raw.error then
      cb(nil, nil, raw.error)
      return
    end
    if type(raw.file) == "string" and raw.file ~= "" then
      M.debug_log(
        "locate-production ns="
          .. tostring(ns)
          .. " file="
          .. raw.file
          .. " line="
          .. tostring(raw.line)
          .. " column="
          .. tostring(raw.column)
      )
      cb({
        file = raw.file,
        line = type(raw.line) == "number" and raw.line or nil,
        column = type(raw.column) == "number" and raw.column or nil,
        position_error = raw["position-error"],
      }, nil, nil)
      return
    end
    cb(nil, nil, "not-found")
  end
  local function query(transport)
    if transport == "bb" then
      M.bb_locate_production(M.locate_production_request(roots, ns, production, macros, skip), handle)
      return
    end
    M.eval_edn({
      code = M.locate_production_code(roots, ns, production, macros, skip),
      origin_bufnr = opts.origin_bufnr,
      passive = true,
      on_value = function(value)
        local result, err = edn.decode(value)
        if err then
          handle(nil, "clara-explorer: locate-production returned invalid EDN: " .. err)
          return
        end
        handle(result, nil)
      end,
      on_error = function(msg) handle(nil, msg) end,
    })
  end
  if opts.transport then
    query(opts.transport)
  else
    M.with_transport(query, { origin_bufnr = opts.origin_bufnr })
  end
end

return M
