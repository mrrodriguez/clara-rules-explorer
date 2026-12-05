--- Clara Explorer Neovim client: commands, dispatcher, context gathering.
-- Structural skeleton via `structural` (tree-sitter); token resolution via
-- `token` (byte-based port); transport via `conjure`; UI via `picker`/`jump`.

local edn = require("clara-explorer.edn")
local token = require("clara-explorer.token")
local structural = require("clara-explorer.structural")
local conjure = require("clara-explorer.conjure")
local picker = require("clara-explorer.picker")
local jump = require("clara-explorer.jump")

local M = {}

--- Byte offset of a 0-indexed (row, col) in a buffer's line array.
local function offset_of(lines, row, col)
  local acc = 0
  for i = 1, row do
    acc = acc + #lines[i] + 1
  end
  return acc + col
end

--- Gather navigation context at (row, col) in `bufnr` (0-indexed row/col).
-- Returns `{production, kind, side, caller_ns, token}`.
--
-- The caller namespace is the buffer's own `ns` form even when Conjure is not
-- loaded (`conjure.extract` absent, eg. a lazy-loaded Conjure or pure REPL-free
-- usage), so an offline query still names its namespace and enclosing
-- production instead of silently degrading to global navigation.
function M.context(bufnr, row, col)
  local lines = vim.api.nvim_buf_get_lines(bufnr, 0, -1, false)
  local src = table.concat(lines, "\n")
  local cursor = offset_of(lines, row, col)
  local enc = structural.enclosing_production(bufnr, row, col)
  local caller_ns = conjure.current_ns() or jump.ns_name_from_text(src)

  if enc then
    local form_start = offset_of(lines, enc.range[1], enc.range[2])
    local side = token.side_at_point(src, form_start, cursor)
    local tok = token.token_at_point(src, form_start, side, cursor)
    local production = (enc.name and caller_ns) and (caller_ns .. "/" .. enc.name) or nil
    return { production = production, kind = enc.kind, side = side, caller_ns = caller_ns, token = tok }
  end

  return {
    production = nil,
    kind = nil,
    side = nil,
    caller_ns = caller_ns,
    token = token.token_at_point(src, nil, nil, cursor),
  }
end
--- Handle a decoded navigate result: relay `error`, else choose/jump to targets.
-- ORIGIN_BUFNR is the source buffer the query came from.  It rides along to
-- `jump.jump` so an offline jump can derive its default source root from that
-- buffer's project; without it the first jump to a file that is not already
-- open has nothing to search.
function M.handle_result(result, caller_ns, origin_bufnr)
  conjure.debug_log("handle-result", result)
  if result.error then
    vim.notify(result.error, vim.log.levels.INFO)
    return
  end
  picker.choose_or_jump(
    result.direction,
    result.type,
    result.targets,
    function(target) jump.jump(target, { caller_ns = caller_ns, origin_bufnr = origin_bufnr }) end
  )
end

--- Shared dispatcher for producer (`"lhs"`) / consumer (`"rhs"`) navigation.
-- With no session, `auto` runs over bb: the raw token is sent with `:ns-form`
-- for the backend to resolve, and no token resolution or transport probe is
-- attempted (both would hang on a missing Conjure connection).
function M.navigate(side)
  if not conjure.require_transport(conjure.transport()) then return end
  local bufnr = vim.api.nvim_get_current_buf()
  local win = vim.api.nvim_get_current_win()
  local crow, ccol = unpack(vim.api.nvim_win_get_cursor(0))
  local ctx = M.context(bufnr, crow - 1, ccol)
  local ns_form = jump.ns_form_of_buffer(bufnr)
  conjure.debug_log("navigate side=" .. tostring(side) .. " ctx=" .. vim.inspect(ctx))

  if not ctx.token then
    vim.notify("not on a fact type", vim.log.levels.INFO)
    return
  end
  if side == "rhs" and ctx.kind == "query" then
    vim.notify("queries have no RHS", vim.log.levels.INFO)
    return
  end
  if not ctx.production and side == "lhs" then
    vim.notify("not inside a rule/query", vim.log.levels.INFO)
    return
  end

  -- Resolve the token to fully-qualified form first when a REPL is connected
  -- (bb mode just has no explorer JVM on it), then choose the transport: nREPL
  -- when the connected session has a running explorer system, bb otherwise.
  local function send(resolved_token)
    conjure.debug_log("navigate resolved-token=" .. tostring(resolved_token))
    -- `origin_bufnr` routes the transport probe through the source buffer, so
    -- the probe still finds a client when navigate is invoked from a command
    -- line or a picker.
    conjure.with_transport(function(transport)
      conjure.debug_log("navigate transport=" .. tostring(transport))
      if transport == "bb" then
        conjure.bb_selection(function(selection)
          if not selection then return end
          local input = conjure.navigate_input({
            production = ctx.production,
            side = side,
            caller_ns = ctx.caller_ns,
            token = resolved_token,
            ns_form = ns_form,
          })
          conjure.bb_eval(selection, input, function(result, err)
            if vim.api.nvim_win_is_valid(win) then vim.api.nvim_set_current_win(win) end
            if err then
              vim.notify(err, vim.log.levels.ERROR)
              return
            end
            if not result then
              vim.notify("clara-explorer: no result from navigate", vim.log.levels.ERROR)
              return
            end
            M.handle_result(result, ctx.caller_ns, bufnr)
          end)
        end)
        return
      end

      local code = conjure.navigate_code({
        production = ctx.production,
        side = side,
        caller_ns = ctx.caller_ns,
        token = resolved_token,
        ns_form = ns_form,
      })

      conjure.eval_edn({
        code = code,
        bufnr = bufnr,
        win = win,
        origin_bufnr = bufnr,
        passive = true,
        on_value = function(value, _, cb_win)
          if vim.api.nvim_win_is_valid(cb_win) then vim.api.nvim_set_current_win(cb_win) end
          local result, err = edn.decode(value)
          if err then
            vim.notify(err, vim.log.levels.ERROR)
            return
          end
          M.handle_result(result, ctx.caller_ns, bufnr)
        end,
        on_error = function(msg) vim.notify(msg, vim.log.levels.ERROR) end,
      })
    end, { origin_bufnr = bufnr })
  end

  if not conjure.connected() then
    send(ctx.token)
    return
  end
  conjure.resolve_token({
    caller_ns = ctx.caller_ns,
    token = ctx.token,
    bufnr = bufnr,
    win = win,
    on_resolved = function(fq) send(fq or ctx.token) end,
  })
end

--- `:ClaraExplorerRefresh` — re-derive annotations and re-warm the analysis.
function M.refresh()
  if not conjure.connected() then
    vim.notify("Not connected to a Conjure Clojure REPL", vim.log.levels.WARN)
    return
  end
  -- A refresh means the REPL state changed, so cached answers about it (the REPL's
  -- project directory, used as the default source root) are dropped.
  jump.clear_caches()
  conjure.with_transport(function(transport)
    if transport == "bb" then
      vim.notify(
        "clara-explorer: refresh is a no-op in bb mode (re-persist the artifacts to pick up changes)",
        vim.log.levels.INFO
      )
      return
    end
    conjure.eval_edn({
      code = "(do (require 'clara.explorer.server.serve)\n     (clara.explorer.server.serve/reload-annotations!))",
      passive = true,
      on_value = function() vim.notify("clara-explorer: analysis refreshed", vim.log.levels.INFO) end,
      on_error = function(msg) vim.notify(msg, vim.log.levels.ERROR) end,
    })
  end)
end

local swap_opts_by_buf = {}

--- Session-swap forms: balanced-paren templates filled via `:format`, so the
-- parens stay inspectable instead of split across `..` concats.
local SWAP_DEFAULT_FORM = [[(do (require 'clara.explorer.server.client)
     (clara.explorer.server.client/swap-session!))]]

local SWAP_OPTS_FORM = [[(do (require 'clara.explorer.server.client)
     (clara.explorer.server.client/swap-session! %s))]]

--- Eval a session-swap (or the registered default) and cache the last opts.
function M.perform_swap(raw, bufnr)
  local trimmed = (raw or ""):gsub("^%s+", ""):gsub("%s+$", "")
  local use_default = trimmed == ""
  if not use_default then swap_opts_by_buf[bufnr] = trimmed end
  local code
  if use_default then
    code = SWAP_DEFAULT_FORM
  else
    code = SWAP_OPTS_FORM:format(trimmed)
  end
  conjure.eval_edn({
    code = code,
    passive = true,
    on_value = function() vim.notify("clara-explorer: session swapped", vim.log.levels.INFO) end,
    on_error = function(msg) vim.notify(msg, vim.log.levels.ERROR) end,
  })
end

--- `:ClaraExplorerSwapSession` — prompt (re-prompt when `bang` is `"!"`), cache
-- last per buffer.
function M.swap_session(bang)
  if not conjure.connected() then
    vim.notify("Not connected to a Conjure Clojure REPL", vim.log.levels.WARN)
    return
  end
  local bufnr = vim.api.nvim_get_current_buf()
  local cached = swap_opts_by_buf[bufnr]
  conjure.with_transport(function(transport)
    if transport == "bb" then
      vim.notify("clara-explorer: swap-session is a no-op in bb mode", vim.log.levels.INFO)
      return
    end
    if bang ~= "!" and cached ~= nil then
      M.perform_swap(cached, bufnr)
      return
    end
    vim.ui.input({ prompt = "Swap opts (EDN map, empty for default): " }, function(input)
      if input == nil then
        return -- cancelled
      end
      M.perform_swap(input, bufnr)
    end)
  end)
end

--- `:ClaraExplorerToggleTransport` — toggle between the nREPL and bb transports.
function M.toggle_transport()
  vim.g.clara_explorer_transport = conjure.bb_transport_p() and "nrepl" or "bb"
  vim.notify("clara-explorer: transport is now " .. vim.g.clara_explorer_transport, vim.log.levels.INFO)
end

--- `:ClaraExplorerTransportStatus` — report the configured and effective transport.
function M.transport_status()
  local configured = conjure.transport()
  local connected = conjure.connected() and "yes" or "no"
  conjure.with_transport(function(effective)
    local server
    if conjure.server_available_cache == nil then
      server = "unknown"
    elseif conjure.server_available_cache then
      server = "yes"
    else
      server = "no"
    end
    local lines = {
      "clara-explorer transport status",
      "",
      "effective       " .. effective,
      "configured      " .. configured,
      "connected       " .. connected,
      "explorer-server " .. server,
    }
    -- A scratch buffer (not `vim.notify`/`nvim_echo`) gives the full status in a
    -- persistent window that neither vanishes nor triggers the Conjure HUD.
    conjure.show_scratch("clara-explorer://transport-status", lines, "clojure")
  end)
end

--- `:ClaraExplorerShowProducerProvenance` / `:ClaraExplorerShowConsumerProvenance`
-- — open the fact type provenance view for the type at the cursor, walking
-- DIRECTION (`"producer"` upstream, `"consumer"` downstream).
function M.show_provenance(direction) require("clara-explorer.provenance").open(direction) end

--- `:ClaraExplorerSelectUnit` — re-prompt for the bb transport's registry unit.
function M.select_unit()
  if not conjure.bb_transport_p() then
    vim.notify(
      "clara-explorer: warning — unit selection only affects the bb transport (currently nrepl)",
      vim.log.levels.WARN
    )
    return
  end
  conjure.bb_select_unit(function(sel)
    if sel then vim.notify("clara-explorer: bb unit set", vim.log.levels.INFO) end
  end)
end

return M
