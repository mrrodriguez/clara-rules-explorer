--- Tier 2: real modules, mocked Conjure transport + picker + jump.  Asserts the
-- Clojure payload is built correctly, EDN is parsed, 0/1/N dispatch works,
-- the jump path is invoked with the right target, and the `cb` error path
-- surfaces nREPL errors.

local conjure = require("clara-explorer.conjure")
local init = require("clara-explorer.init")
local jump_mod = require("clara-explorer.jump")

local function stub_eval(fn) package.loaded["conjure.eval"] = { ["eval-str"] = fn } end

local function with_restore(tbl, key, stub, fn)
  local orig = tbl[key]
  tbl[key] = stub
  local ok, err = pcall(fn)
  tbl[key] = orig
  assert(ok, err)
end

describe("conjure.navigate_code", function()
  it("builds the shared client/navigate form", function()
    local code = conjure.navigate_code({
      production = "ns/rule",
      side = "rhs",
      caller_ns = "ns",
      token = "map->X",
    })
    assert.are.same(
      [[(do (require 'clara.explorer.server.editor.client)
     (clara.explorer.server.editor.client/navigate {:production "ns/rule" :side :rhs :caller-ns "ns" :token "map->X"}))]],
      code
    )
  end)

  it("omits :production for the global path", function()
    local code = conjure.navigate_code({ production = nil, side = "rhs", caller_ns = "ns", token = "map->X" })
    assert.is_nil(code:find(":production", 1, true))
    assert.truthy(code:find(":caller-ns", 1, true))
  end)

  it("escapes strings in tokens", function()
    local code = conjure.navigate_code({ production = nil, side = nil, caller_ns = nil, token = 'a"b' })
    assert.truthy(code:match('\\"'))
  end)
end)

describe("conjure.err_summary", function()
  it("returns head plus Caused by line", function()
    local summary = conjure.err_summary("boom\n  at x\nCaused by: reason\n  at y")
    assert.are.same("boom | Caused by: reason", summary)
  end)

  it("returns empty for empty input", function()
    assert.are.same("", conjure.err_summary(""))
    assert.are.same("", conjure.err_summary(nil))
  end)
end)

describe("conjure.eval_edn", function()
  it("delivers the value string to on_value with captured bufnr/win", function()
    stub_eval(function(opts) opts["on-result"]('{:direction :producer :type "X" :targets []}') end)
    local got_val, got_buf, got_win
    conjure.eval_edn({
      code = "x",
      bufnr = 1,
      win = 2,
      on_value = function(v, b, w)
        got_val, got_buf, got_win = v, b, w
      end,
      on_error = function() error("should not surface an error") end,
    })
    assert.are.same('{:direction :producer :type "X" :targets []}', got_val)
    assert.are.same(1, got_buf)
    assert.are.same(2, got_win)
  end)

  it("surfaces nREPL err/ex via the cb path", function()
    stub_eval(
      function(opts) opts.cb({ err = "boom\n  at x\nCaused by: reason", ex = "clojure.lang.ExceptionInfo" }) end
    )
    local err_msg
    conjure.eval_edn({
      code = "x",
      on_value = function() error("should not produce a value") end,
      on_error = function(m) err_msg = m end,
    })
    assert.truthy(err_msg:match("clojure.lang.ExceptionInfo"))
    assert.truthy(err_msg:match("Caused by: reason"))
  end)

  it("ignores stderr-only messages and waits for the value", function()
    stub_eval(function(opts)
      opts.cb({ err = "2026-09-28 INFO [nREPL-session] clara.explorer.server.editor.client - navigate" })
      opts["on-result"]('{:direction :producer :type "X" :targets []}')
    end)
    local value_seen
    conjure.eval_edn({
      code = "x",
      on_value = function(v) value_seen = v end,
      on_error = function() error("stderr-only must not surface an error") end,
    })
    assert.are.same('{:direction :producer :type "X" :targets []}', value_seen)
  end)

  it("on-result wins over a later cb message", function()
    stub_eval(function(opts)
      opts["on-result"]("value")
      opts.cb({ err = "late" })
    end)
    local value_count = 0
    conjure.eval_edn({
      code = "x",
      on_value = function() value_count = value_count + 1 end,
      on_error = function() error("late cb must be ignored") end,
    })
    assert.are.same(1, value_count)
  end)

  it("forwards passive as passive? to eval-str", function()
    local seen_opts
    stub_eval(function(opts) seen_opts = opts end)
    conjure.eval_edn({ code = "x", passive = true })
    assert.is_true(seen_opts["passive?"])
  end)

  it("routes a synchronous eval-str throw to on_error instead of escaping", function()
    -- Conjure throws (rather than calling `cb`) when the current buffer's file
    -- type has no client, which is what an uncoupled eval from the provenance
    -- view used to hit as an E5108.
    stub_eval(function() error("/x/conjure/eval.lua:157: No Conjure client configured for the current file type.") end)
    local err
    conjure.eval_edn({
      code = "x",
      on_value = function() error("must not produce a value") end,
      on_error = function(msg) err = msg end,
    })
    assert.truthy(err:find("No Conjure client configured", 1, true))
  end)

  it("routes a throw to on_error even when an origin buffer is given", function()
    local origin = vim.api.nvim_create_buf(false, true)
    stub_eval(function() error("boom") end)
    local err
    conjure.eval_edn({
      code = "x",
      origin_bufnr = origin,
      on_value = function() error("must not produce a value") end,
      on_error = function(msg) err = msg end,
    })
    assert.truthy(err:find("boom", 1, true))
  end)
end)

describe("init.handle_result dispatch", function()
  it("0 targets -> notify", function()
    with_restore(
      vim,
      "notify",
      function(msg) assert.are.same("No consumer of X", msg) end,
      function() init.handle_result({ direction = "consumer", type = "X", targets = {} }, nil) end
    )
  end)

  it("1 target -> direct jump with the target", function()
    with_restore(
      jump_mod,
      "jump",
      function(target, opts)
        assert.are.same("a/b", target.name)
        assert.are.same("caller.ns", opts.caller_ns)
        assert.are.same(7, opts.origin_bufnr)
      end,
      function()
        init.handle_result({ direction = "producer", type = "X", targets = { { name = "a/b" } } }, "caller.ns", 7)
      end
    )
  end)

  it("N targets -> picker with labels, then jump the choice", function()
    local seen_items
    with_restore(vim.ui, "select", function(items, _opts, cb)
      seen_items = items
      cb(items[2])
    end, function()
      with_restore(
        jump_mod,
        "jump",
        function(target) assert.are.same("c/d", target.name) end,
        function()
          init.handle_result({
            direction = "consumer",
            type = "X",
            targets = {
              { name = "a/b", via = "insert" },
              { name = "c/d", via = "retract" },
            },
          }, nil)
        end
      )
    end)
    assert.are.same({ "a/b", "c/d (retract)" }, seen_items)
  end)

  it("relays a decoded :error map", function()
    with_restore(
      vim,
      "notify",
      function(msg) assert.are.same("no fact type found under cursor", msg) end,
      function() init.handle_result({ error = "no fact type found under cursor" }, nil) end
    )
  end)
end)

describe("init.perform_swap", function()
  it("evals swap-session! with the trimmed opts", function()
    with_restore(
      conjure,
      "eval_edn",
      function(o) assert.truthy(o.code:find("swap-session! {:session foo}", 1, true)) end,
      function() init.perform_swap("  {:session foo}  ", 1) end
    )
  end)

  it("evals the 0-arity default when opts are empty", function()
    with_restore(
      conjure,
      "eval_edn",
      function(o) assert.truthy(o.code:find("swap-session!)", 1, true), "expected 0-arity swap-session! form") end,
      function() init.perform_swap("   ", 1) end
    )
  end)
end)

describe("conjure.connected", function()
  it("is false when the nrepl server module is unavailable", function() assert.is_false(conjure.connected()) end)

  it("reflects the server connected? result", function()
    with_restore(
      package.loaded,
      "conjure.client.clojure.nrepl.server",
      { ["connected?"] = function() return true end },
      function() assert.is_true(conjure.connected()) end
    )
  end)
end)

describe("conjure.eval_edn unavailable", function()
  it("surfaces an error when conjure.eval is missing", function()
    with_restore(package.loaded, "conjure.eval", nil, function()
      local err_msg
      conjure.eval_edn({
        code = "x",
        bufnr = 1,
        win = 2,
        on_value = function() error("should not produce a value") end,
        on_error = function(m) err_msg = m end,
      })
      assert.are.same("clara-explorer: conjure.eval unavailable", err_msg)
    end)
  end)
end)

describe("init.navigate guards", function()
  local function with_nav_env(ctx, err, side, notify_cb)
    with_restore(conjure, "connected", function() return true end, function()
      with_restore(vim.api, "nvim_get_current_buf", function() return 1 end, function()
        with_restore(vim.api, "nvim_get_current_win", function() return 1 end, function()
          with_restore(vim.api, "nvim_win_get_cursor", function() return { 1, 0 } end, function()
            with_restore(
              conjure,
              "navigation_context",
              function(_buf, _line, _col, cb) cb(ctx, err, "nrepl") end,
              function()
                with_restore(vim, "notify", notify_cb, function() init.navigate(side) end)
              end
            )
          end)
        end)
      end)
    end)
  end

  it("notifies when navigation-context fails", function()
    with_nav_env(
      nil,
      "clara-explorer: cursor position is outside the buffer",
      "lhs",
      function(msg) assert.are.same("clara-explorer: cursor position is outside the buffer", msg) end
    )
  end)

  it("notifies when not on a fact type", function()
    with_nav_env(
      { token = nil, kind = "rule", production = "ns/r" },
      nil,
      "lhs",
      function(msg) assert.are.same("not on a fact type", msg) end
    )
  end)

  it("rejects RHS navigation on a query", function()
    with_nav_env(
      { token = "X", kind = "query", production = "ns/q" },
      nil,
      "rhs",
      function(msg) assert.are.same("queries have no RHS", msg) end
    )
  end)

  it("rejects LHS navigation outside a rule/query", function()
    with_nav_env(
      { token = "X", kind = nil, production = nil },
      nil,
      "lhs",
      function(msg) assert.are.same("not inside a rule/query", msg) end
    )
  end)
end)

describe("init.swap_session", function()
  local function prime_swap_cache(bufnr, raw)
    with_restore(conjure, "eval_edn", function() end, function() init.perform_swap(raw, bufnr) end)
  end

  local function with_swap_env(bufnr, fn)
    with_restore(conjure, "connected", function() return true end, function()
      with_restore(vim.g, "clara_explorer_transport", "nrepl", function()
        with_restore(vim.api, "nvim_get_current_buf", function() return bufnr end, fn)
      end)
    end)
  end

  it("reuses the cached opts without re-prompting", function()
    prime_swap_cache(71, "{:session foo}")
    local prompted = false
    with_swap_env(71, function()
      with_restore(vim.ui, "input", function() prompted = true end, function()
        with_restore(
          conjure,
          "eval_edn",
          function(o) assert.truthy(o.code:find("swap-session! {:session foo}", 1, true)) end,
          function() init.swap_session(nil) end
        )
      end)
    end)
    assert.is_false(prompted)
  end)

  it("re-prompts on bang even when cached", function()
    prime_swap_cache(72, "{:session foo}")
    local prompted = false
    with_swap_env(72, function()
      with_restore(vim.ui, "input", function() prompted = true end, function() init.swap_session("!") end)
    end)
    assert.is_true(prompted)
  end)

  it("prompts when there is no cached opts", function()
    local prompted = false
    with_swap_env(73, function()
      with_restore(vim.ui, "input", function() prompted = true end, function() init.swap_session(nil) end)
    end)
    assert.is_true(prompted)
  end)
end)

describe("conjure.resolve_code", function()
  it("embeds caller-ns and token as string literals", function()
    local code = conjure.resolve_code("my.ns", "Doc.")
    assert.truthy(code:find('(symbol "my.ns")', 1, true))
    assert.truthy(code:find("(read-string token-text)", 1, true))
  end)

  it("escapes quotes in tokens", function()
    local code = conjure.resolve_code("ns", 'a"b')
    assert.truthy(code:find('\\"', 1, true))
  end)

  it("matches the canonical template shape", function()
    local code = conjure.resolve_code("ns", "tok")
    for _, frag in ipairs({
      "(find-ns ns-sym)",
      "(auto-keyword? token-text)",
      "(String/.endsWith n",
      "(Class/.getName v)",
      "(ns-resolve the-ns target)",
      "(keyword? form) (str form)",
      "(nil? form) nil",
      "(or (vector? form) (map? form)) (pr-str form)",
    }) do
      assert.truthy(code:find(frag, 1, true), "missing: " .. frag)
    end
  end)
end)

describe("conjure.resolve_token", function()
  it("delivers the fq string on a value", function()
    stub_eval(function(opts) opts["on-result"]('"fq.Doc"') end)
    local got
    conjure.resolve_token({
      caller_ns = "ns",
      token = "Doc",
      on_resolved = function(fq) got = fq end,
    })
    assert.are.same("fq.Doc", got)
  end)

  it("falls back to nil on nil value", function()
    stub_eval(function(opts) opts["on-result"]("nil") end)
    local got = "sentinel"
    conjure.resolve_token({
      caller_ns = "ns",
      token = "Doc",
      on_resolved = function(fq) got = fq end,
    })
    assert.is_nil(got)
  end)

  it("falls back to nil on transport error", function()
    stub_eval(function(opts) opts.cb({ err = "boom", ex = "ex" }) end)
    local got = "sentinel"
    conjure.resolve_token({
      caller_ns = "ns",
      token = "Doc",
      on_resolved = function(fq) got = fq end,
    })
    assert.is_nil(got)
  end)
end)

describe("init.navigate resolves before sending", function()
  local function with_resolve_env(ctx, resolve_fn, eval_fn)
    with_restore(conjure, "connected", function() return true end, function()
      with_restore(vim.g, "clara_explorer_transport", "nrepl", function()
        with_restore(vim.api, "nvim_get_current_buf", function() return 1 end, function()
          with_restore(vim.api, "nvim_get_current_win", function() return 1 end, function()
            with_restore(vim.api, "nvim_win_get_cursor", function() return { 1, 0 } end, function()
              with_restore(
                conjure,
                "navigation_context",
                function(_buf, _line, _col, cb) cb(ctx, nil, "nrepl") end,
                function()
                  with_restore(conjure, "resolve_token", resolve_fn, function()
                    with_restore(conjure, "eval_edn", eval_fn, function() init.navigate("lhs") end)
                  end)
                end
              )
            end)
          end)
        end)
      end)
    end)
  end

  local ctx = {
    production = "ns/rule",
    kind = "rule",
    side = "lhs",
    caller_ns = "ns",
    ns_form = "(ns ns)",
    token = "Doc",
  }

  it("sends the resolved token and keeps caller-ns and ns-form", function()
    local seen
    with_resolve_env(ctx, function(o) o.on_resolved("fq.Doc") end, function(o) seen = o.code end)
    assert.truthy(seen:find(':token "fq.Doc"', 1, true))
    assert.truthy(seen:find(':caller-ns "ns"', 1, true))
    assert.truthy(seen:find(':ns-form "(ns ns)"', 1, true))
  end)

  it("falls back to the raw token when resolution fails", function()
    local seen
    with_resolve_env(ctx, function(o) o.on_resolved(nil) end, function(o) seen = o.code end)
    assert.truthy(seen:find(':token "Doc"', 1, true))
  end)

  it("marks the navigate eval passive (no Conjure log HUD)", function()
    local passive
    with_resolve_env(ctx, function(o) o.on_resolved("fq.Doc") end, function(o) passive = o.passive end)
    assert.is_true(passive)
  end)

  it("smoke: nREPL navigate and cursor-provenance flow through shared navigation-context", function()
    local buf = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_set_current_buf(buf)
    vim.api.nvim_buf_set_lines(buf, 0, -1, false, {
      "(ns my.ns)",
      ";; 日本語 😀",
      "(r/defrule r [?x <- Doc] => 1)",
    })
    vim.api.nvim_win_set_cursor(0, { 3, 20 }) -- 'D' of Doc
    local eval_codes = {}
    local handled, prov_input, prov_opts
    local provenance = require("clara-explorer.provenance")

    with_restore(conjure, "connected", function() return true end, function()
      with_restore(vim.g, "clara_explorer_transport", "nrepl", function()
        with_restore(
          init,
          "handle_result",
          function(result, caller_ns) handled = { result = result, caller_ns = caller_ns } end,
          function()
            with_restore(provenance, "open_root", function(input, _origin, opts)
              prov_input = input
              prov_opts = opts
            end, function()
              stub_eval(function(opts)
                eval_codes[#eval_codes + 1] = opts.code
                if opts.code:find("client/navigation-context", 1, true) then
                  opts["on-result"](
                    '{:production "my.ns/r" :kind :rule :side :lhs :caller-ns "my.ns" :ns-form "(ns my.ns)" :token "Doc"}'
                  )
                elseif opts.code:find("ns-resolve", 1, true) then
                  opts["on-result"]('"fq.Doc"')
                elseif opts.code:find("client/navigate", 1, true) then
                  opts["on-result"]('{:direction :producer :type "fq.Doc" :targets []}')
                end
              end)
              init.navigate("lhs")
              provenance.open("producer")
            end)
          end
        )
      end)
    end)

    assert.are.same(5, #eval_codes)
    assert.truthy(eval_codes[1]:find(":cursor {:line 3 :column 21}", 1, true))
    assert.truthy(eval_codes[3]:find(':token "fq.Doc"', 1, true))
    assert.truthy(eval_codes[3]:find(':ns-form "(ns my.ns)"', 1, true))
    assert.are.same("my.ns", handled.caller_ns)
    assert.are.same("fq.Doc", handled.result.type)
    assert.are.same("my.ns/r", prov_input.node.input.production)
    assert.are.same("lhs", prov_input.node.input.side)
    assert.are.same("fq.Doc", prov_input.node.input.token)
    assert.are.same("(ns my.ns)", prov_input.node.input.ns_form)
    assert.are.same({ transport = "nrepl" }, prov_opts)
    vim.api.nvim_buf_delete(buf, { force = true })
  end)
end)

-- ---------------------------------------------------------------------------
-- Fact type provenance transport

local function decoded_input(input)
  local value, err = require("clara-explorer.edn").decode(input)
  assert.is_nil(err)
  return value
end

describe("conjure.provenance_input", function()
  it("encodes a cursor root as nested EDN maps", function()
    local input = conjure.provenance_input({
      node = {
        kind = "cursor",
        input = { production = "ns/rule", side = "lhs", caller_ns = "ns", token = "Doc" },
      },
      direction = "producer",
      depth = 0,
      ancestors = {},
    })
    assert.are.same({
      node = {
        kind = "cursor",
        -- Keyword keys decode to their literal names, so `:caller-ns` is "caller-ns".
        input = { production = "ns/rule", side = "lhs", ["caller-ns"] = "ns", token = "Doc" },
      },
      direction = "producer",
      depth = 0,
      ancestors = {},
    }, decoded_input(input))
  end)

  it("encodes a production root with ancestors and :full depth", function()
    local input = conjure.provenance_input({
      node = { kind = "production", name = "ns/rule" },
      direction = "consumer",
      depth = "full",
      ancestors = { "ns/a", "ns/b" },
    })
    local value = decoded_input(input)
    assert.are.same({ kind = "production", name = "ns/rule" }, value.node)
    assert.are.same("consumer", value.direction)
    assert.are.same("full", value.depth)
    assert.are.same({ "ns/a", "ns/b" }, value.ancestors)
  end)

  it("keeps the structural side separate from the direction", function()
    local input = conjure.provenance_input({
      node = { kind = "cursor", input = { side = "lhs", caller_ns = "ns", token = "Doc" } },
      direction = "consumer",
      depth = 2,
      ancestors = {},
    })
    local value = decoded_input(input)
    assert.are.same("lhs", value.node.input.side)
    assert.are.same("consumer", value.direction)
    assert.are.same(2, value.depth)
  end)

  it("omits the optional cursor keys entirely", function()
    local input = conjure.provenance_input({
      node = { kind = "cursor", input = { caller_ns = "ns", token = "Doc" } },
      direction = "producer",
      depth = 0,
      ancestors = {},
    })
    local value = decoded_input(input)
    assert.is_nil(value.node.input.production)
    assert.is_nil(value.node.input.side)
  end)

  it("escapes string values", function()
    local input = conjure.provenance_input({
      node = { kind = "cursor", input = { caller_ns = "ns", token = 'a"b' } },
      direction = "producer",
      depth = 0,
      ancestors = {},
    })
    assert.truthy(input:match('\\"'))
    assert.are.same('a"b', decoded_input(input).node.input.token)
  end)
end)

describe("conjure.provenance_code", function()
  it("calls client/fact-type-provenance with the encoded input", function()
    local payload = {
      node = { kind = "production", name = "ns/rule" },
      direction = "producer",
      depth = 0,
      ancestors = {},
    }
    local code = conjure.provenance_code(payload)
    assert.truthy(code:find("(clara.explorer.server.editor.client/fact-type-provenance {", 1, true))
    assert.truthy(code:find(conjure.provenance_input(payload), 1, true))
  end)
end)

describe("conjure.eval_edn origin routing", function()
  it("runs the eval with the origin buffer current", function()
    local origin = vim.api.nvim_create_buf(false, true)
    local view = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_set_current_buf(view)
    local seen
    stub_eval(function(opts)
      seen = vim.api.nvim_get_current_buf()
      opts["on-result"]("1")
    end)
    conjure.eval_edn({ code = "x", bufnr = view, origin_bufnr = origin, on_value = function() end })
    assert.are.same(origin, seen)
    assert.are.same(view, vim.api.nvim_get_current_buf())
  end)

  it("leaves the current buffer alone when no origin is given", function()
    local view = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_set_current_buf(view)
    local seen
    stub_eval(function(opts)
      seen = vim.api.nvim_get_current_buf()
      opts["on-result"]("1")
    end)
    conjure.eval_edn({ code = "x", bufnr = view, on_value = function() end })
    assert.are.same(view, seen)
  end)
end)
