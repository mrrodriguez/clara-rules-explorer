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

--- Current buffer namespace (like CIDER's `cider-current-ns`), or nil.
function M.current_ns()
  local ok, extract = pcall(require, "conjure.extract")
  if ok and extract and extract.context then
    local ok2, ns = pcall(extract.context)
    if ok2 and type(ns) == "string" and ns ~= "" then return ns end
  end
  local ctx = vim.b["conjure#context"]
  if type(ctx) == "string" and ctx ~= "" then return ctx end
  return nil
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
local NAVIGATE_FORM = [[(do (require 'clara.explorer.server.client)
     (clara.explorer.server.client/navigate {%s}))]]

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
local PROVENANCE_FORM = [[(do (require 'clara.explorer.server.client)
     (clara.explorer.server.client/fact-type-provenance %s))]]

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
    code = "(try (some? ((requiring-resolve 'clara.explorer.server.client/get-current-system))) (catch Throwable _ false))",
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

--- Serialize a production-macro table (`{defrule = "rule"}`) as the EDN map
-- `{"defrule" :rule}` the shared source-context operation takes. Keys are
-- sorted so the request is deterministic.
function M.source_context_macros(macros)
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
function M.source_context_request(source, line, column, macros)
  return table.concat({
    "{:source ",
    M.edn_string(source),
    " :cursor {:line ",
    tostring(math.floor(line)),
    " :column ",
    tostring(math.floor(column)),
    "} :production-macros ",
    M.source_context_macros(macros),
    "}",
  })
end

--- Clojure form that answers a source-context request over nREPL.
local SOURCE_CONTEXT_FORM = [[((requiring-resolve 'clara.explorer.server.client/navigation-context) %s)]]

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

--- Build the nREPL form for a source-context request over SOURCE.
-- SOURCE is a `(str chunk ...)' of bounded literals, not one literal: a
-- 10K-line buffer exceeds the JVM's class-file string-constant limit and a
-- single large literal fails to compile.
function M.source_context_code(source, line, column, macros)
  local literals = {}
  for _, chunk in ipairs(M.source_chunks(source)) do
    literals[#literals + 1] = M.edn_string(chunk)
  end
  local request = table.concat({
    "{:source (str ",
    table.concat(literals, " "),
    ") :cursor {:line ",
    tostring(math.floor(line)),
    " :column ",
    tostring(math.floor(column)),
    "} :production-macros ",
    M.source_context_macros(macros),
    "}",
  })
  return SOURCE_CONTEXT_FORM:format(request)
end

--- Answer REQUEST_EDN through `bb editor-client.bb --source-context`.
-- The request is the whole buffer, so it goes to the subprocess on stdin —
-- never argv, which has OS limits and is visible in the process list. Debug
-- tracing records sizes and the exit status only, never the request or the
-- response's `:ns-form`.
function M.bb_source_context(request_edn, cb)
  local script = M.bb_script()
  M.debug_log("bb-source-context script=" .. script)
  M.debug_log("bb-source-context request-bytes=" .. #request_edn)
  if vim.fn.filereadable(script) ~= 1 then
    cb(nil, "clara-explorer: editor-client.bb not found at " .. script)
    return
  end
  local function on_exit(out)
    vim.schedule(function()
      M.debug_log(
        "bb-source-context exit="
          .. tostring(out.code)
          .. " stdout-bytes="
          .. #(out.stdout or "")
          .. " stderr="
          .. tostring(out.stderr)
      )
      if out.code ~= 0 then
        local msg
        if out.code then
          msg = "clara-explorer: bb source-context failed (exit " .. out.code .. ")"
        else
          msg = "clara-explorer: bb source-context failed (terminated by signal " .. tostring(out.signal) .. ")"
        end
        local details = vim.trim(out.stderr or "")
        if details ~= "" then msg = msg .. ": " .. details end
        cb(nil, msg)
        return
      end
      local result, err = edn.decode(out.stdout or "")
      if err then
        cb(nil, "clara-explorer: bb source-context returned invalid EDN: " .. err)
        return
      end
      cb(result, nil)
    end)
  end
  local ok, spawn_err = pcall(
    vim.system,
    { "bb", script, "--source-context" },
    { text = true, stdin = request_edn },
    on_exit
  )
  if not ok then cb(nil, "clara-explorer: bb not found (" .. tostring(spawn_err) .. ")") end
end

--- Answer the shared navigation context for SOURCE at LINE/COLUMN on TRANSPORT
-- (`"bb"`, the default, or `"nrepl"`). MACROS is the production-macro table.
-- `opts.origin_bufnr` is forwarded to the nREPL path; the bb path needs no
-- buffer. The source is a whole buffer, so neither path logs it: bb receives it
-- on stdin and nREPL as bounded literals.
-- Mirrors `editor/emacs/clara-explorer.el`'s `clara-explorer--source-context`.
function M.source_context(source, line, column, macros, cb, opts)
  opts = opts or {}
  if (opts.transport or "bb") == "bb" then
    M.bb_source_context(M.source_context_request(source, line, column, macros), cb)
    return
  end
  M.eval_edn({
    code = M.source_context_code(source, line, column, macros),
    origin_bufnr = opts.origin_bufnr,
    passive = true,
    redact = true,
    on_value = function(value)
      local result, err = edn.decode(value)
      if err then
        cb(nil, "clara-explorer: source-context returned invalid EDN: " .. err)
        return
      end
      cb(result, nil)
    end,
    on_error = function(msg) cb(nil, msg) end,
  })
end

return M
