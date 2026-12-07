--- Tier 2: shared source operations (`navigation-context`, `production-position`,
-- `locate-production`) — cursor/code-point conversion, whole-buffer snapshots,
-- production macros, source chunking, redaction, stdin-only bb transport, and
-- real `bb` integration smoke tests.

local conjure = require("clara-explorer.conjure")
local edn = require("clara-explorer.edn")
local init = require("clara-explorer.init")
local provenance = require("clara-explorer.provenance")

local function with_restore(tbl, key, stub, fn)
  local orig = tbl[key]
  tbl[key] = stub
  local ok, err = pcall(fn)
  tbl[key] = orig
  assert(ok, err)
end

local function stub_eval(fn) package.loaded["conjure.eval"] = { ["eval-str"] = fn } end

describe("conjure.production_macros", function()
  it("defaults to defrule/defquery, replaces on custom config, and filters invalid kinds", function()
    with_restore(
      vim.g,
      "clara_explorer_production_macros",
      nil,
      function() assert.are.same({ defrule = "rule", defquery = "query" }, conjure.production_macros()) end
    )
    with_restore(
      vim.g,
      "clara_explorer_production_macros",
      { defdata = "rule", defview = "query", bogus = "other" },
      function() assert.are.same({ defdata = "rule", defview = "query" }, conjure.production_macros()) end
    )
    with_restore(
      vim.g,
      "clara_explorer_production_macros",
      {},
      function() assert.are.same({}, conjure.production_macros()) end
    )
  end)
end)

describe("conjure cursor conversion and buffer snapshot", function()
  it("round-trips byte columns and 1-based Unicode code-point columns", function()
    local cases = {
      { "ascii", "Application", 0, 1 },
      { "ascii-eol", "Application", #"Application", 12 },
      { "tab", "\tApplication", 1, 2 },
      { "cjk", "日本語 A", #"日本語 ", 5 },
      { "astral", "😀 A", #"😀 ", 3 },
      { "combining", "e\204\129 A", #"e\204\129 ", 4 },
      { "zwj", "👨‍👩‍👧 A", #"👨‍👩‍👧 ", 7 },
      { "empty", "", 0, 1 },
    }
    for _, case in ipairs(cases) do
      local label, line_text, byte_col, expected_col = case[1], case[2], case[3], case[4]
      assert.are.same(expected_col, conjure.byte_col_to_column(line_text, byte_col), label .. " -> col")
      assert.are.same(byte_col, conjure.column_to_byte_col(line_text, expected_col), label .. " -> byte")
    end
    assert.is_nil(conjure.byte_col_to_column("abc", 4))
    assert.is_nil(conjure.byte_col_to_column("abc", -1))
    assert.is_nil(conjure.column_to_byte_col("abc", 0))
    assert.is_nil(conjure.column_to_byte_col("abc", 5))
  end)

  it("snapshots whole unsaved buffer text with code-point cursor coordinates", function()
    local dir = vim.fs.normalize(vim.fn.getcwd() .. "/target/snapshot-spec")
    vim.fn.mkdir(dir, "p")
    local file = dir .. "/unsaved.clj"
    vim.fn.writefile({ "(ns disk.ns)", "(r/defrule disk-rule [DiskType] => 1)" }, file)
    local buf = vim.api.nvim_create_buf(false, false)
    vim.api.nvim_buf_set_name(buf, file)
    vim.api.nvim_buf_set_lines(buf, 0, -1, false, {
      "(ns unsaved.ns)",
      ";; 😀 e\204\129",
      "  ;; 日本語 [?x <- LiveType]",
    })
    local line3 = "  ;; 日本語 [?x <- LiveType]"
    local byte_col = line3:find("LiveType", 1, true) - 1
    local snap = conjure.buffer_snapshot(buf, 3, byte_col)
    assert.are.same("(ns unsaved.ns)\n;; 😀 e\204\129\n  ;; 日本語 [?x <- LiveType]", snap.source)
    assert.are.same(3, snap.line)
    -- 2 spaces + 2 ';' + 1 space + 3 CJK + 1 space + 6 "[?x <-" + 1 space = 16 -> col 17
    assert.are.same(17, snap.column)
    vim.api.nvim_buf_delete(buf, { force = true })
    vim.fn.delete(dir, "rf")
  end)
end)

describe("conjure.navigation_context", function()
  it("resolves transport once, maps fields, and never logs source or ns-form", function()
    local buf = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_buf_set_lines(buf, 0, -1, false, { "(ns TOP-SECRET-NS)", "(r/defrule r [Doc] => 1)" })
    local logs = {}
    local seen, got_ctx, got_err, got_transport
    with_restore(conjure, "debug_log", function(msg) logs[#logs + 1] = msg end, function()
      with_restore(conjure, "with_transport", function(cb) cb("bb") end, function()
        with_restore(conjure, "navigation_context_for_source", function(source, line, col, macros, cb, opts)
          seen = { source = source, line = line, col = col, macros = macros, opts = opts }
          cb({
            production = "TOP-SECRET-NS/r",
            kind = "rule",
            side = "lhs",
            ["caller-ns"] = "TOP-SECRET-NS",
            ["ns-form"] = "(ns TOP-SECRET-NS (:require [secret.dep]))",
            token = "Doc",
          }, nil)
        end, function()
          conjure.navigation_context(buf, 2, 14, function(ctx, err, transport)
            got_ctx, got_err, got_transport = ctx, err, transport
          end)
        end)
      end)
    end)
    assert.is_nil(got_err)
    assert.are.same("bb", got_transport)
    assert.are.same(2, seen.line)
    assert.are.same(15, seen.col)
    assert.are.same("bb", seen.opts.transport)
    assert.are.same("TOP-SECRET-NS/r", got_ctx.production)
    assert.are.same("TOP-SECRET-NS", got_ctx.caller_ns)
    assert.are.same("(ns TOP-SECRET-NS (:require [secret.dep]))", got_ctx.ns_form)
    assert.are.same("Doc", got_ctx.token)
    for _, line in ipairs(logs) do
      assert.is_nil(line:find("secret.dep", 1, true))
    end
    vim.api.nvim_buf_delete(buf, { force = true })
  end)

  it("maps error codes and transport errors to user-facing messages", function()
    local buf = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_buf_set_lines(buf, 0, -1, false, { "(ns a)" })
    for code, expected in pairs({
      ["invalid-cursor"] = "outside the buffer",
      ["unreadable-source"] = "could not be read",
      ["navigation-context-failed"] = "navigation-context failed",
    }) do
      local got_ctx, got_err
      with_restore(
        conjure,
        "navigation_context_for_source",
        function(_, _, _, _, cb) cb({ error = code }, nil) end,
        function()
          conjure.navigation_context(buf, 1, 0, function(ctx, err)
            got_ctx, got_err = ctx, err
          end, { transport = "bb" })
        end
      )
      assert.is_nil(got_ctx)
      assert.truthy(got_err:find(expected, 1, true), code)
    end
    vim.api.nvim_buf_delete(buf, { force = true })
  end)
end)

describe("conjure.navigation_context_request", function()
  it("round-trips a hostile source, cursor, and macro table", function()
    local source = 'quote" backslash\\ newline\ntab\tcontrol\1 cr\r\nmultibyte 日本語 😀 combining e'
      .. string.char(0xCC, 0x81)
      .. string.char(0, 8, 12)
    local request = conjure.navigation_context_request(source, 12, 34, { defrule = "rule", defquery = "query" })
    local decoded, err = edn.decode(request)
    assert.is_nil(err)
    assert.are.same(source, decoded.source)
    assert.are.same(12, decoded.cursor.line)
    assert.are.same(34, decoded.cursor.column)
    assert.are.same({ defrule = "rule", defquery = "query" }, decoded["production-macros"])
  end)

  it("sorts macro names so the request is deterministic", function()
    local request = conjure.navigation_context_request("", 1, 1, { zeta = "rule", alpha = "query" })
    assert.truthy(request:find('{"alpha" :query "zeta" :rule}', 1, true))
  end)
end)

describe("conjure.navigation_context_code", function()
  it("calls the client navigation-context fn with the request", function()
    local code = conjure.navigation_context_code('a"b', 3, 4, { defrule = "rule" })
    assert.truthy(code:find("clara.explorer.server.editor.client/navigation-context", 1, true))
    assert.truthy(code:find(':source (str "a\\"b") :cursor {:line 3 :column 4}', 1, true))
  end)

  it("chunks a 10K-line source into bounded literals", function()
    local source = string.rep(";; filler\n", 10000)
    local chunks = conjure.source_chunks(source)
    assert.is_true(#chunks > 1)
    assert.are.same(source, table.concat(chunks))
    for _, chunk in ipairs(chunks) do
      assert.is_true(#chunk <= 30000)
    end
  end)

  it("never splits a multibyte character or collapses its chunk count", function()
    local source = string.rep("日本語😀", 15000)
    local chunks = conjure.source_chunks(source)
    assert.are.same(7, #chunks)
    assert.are.same(source, table.concat(chunks))
    for _, chunk in ipairs(chunks) do
      assert.is_true(#chunk <= 30000)
      assert.truthy(vim.fn.strchars(chunk) > 0)
    end
  end)

  it("handles NUL and empty sources without Vim string APIs", function()
    local source = "a\0" .. string.rep("日本語😀", 15000) .. "\0z"
    local chunks = conjure.source_chunks(source)
    assert.are.same(7, #chunks)
    assert.are.same(source, table.concat(chunks))
    for _, chunk in ipairs(chunks) do
      assert.is_true(#chunk <= 30000)
    end
    assert.are.same({}, conjure.source_chunks(""))
    assert.truthy(conjure.navigation_context_code("", 1, 1, {}):find(":source (str )", 1, true))
  end)
end)

describe("conjure.navigation_context_for_source", function()
  it("sends the source on stdin over bb", function()
    local request
    with_restore(conjure, "bb_navigation_context", function(edn_request, _cb) request = edn_request end, function()
      conjure.navigation_context_for_source("x", 1, 2, { defrule = "rule" }, function() end, { transport = "bb" })
    end)
    assert.truthy(request:find(':source "x"', 1, true))
    assert.is_nil(request:find(":source (str", 1, true))
  end)

  it("sends bounded literals over nrepl", function()
    local code
    with_restore(conjure, "eval_edn", function(opts) code = opts.code end, function()
      conjure.navigation_context_for_source("x", 1, 2, { defrule = "rule" }, function() end, { transport = "nrepl" })
    end)
    assert.truthy(code:find("navigation-context", 1, true))
    assert.truthy(code:find(':source (str "x")', 1, true))
  end)

  it("redacts the source when the nREPL eval fails", function()
    local source = "TOP-SECRET-SOURCE"
    local got
    with_restore(conjure, "last_error", nil, function()
      stub_eval(function(opts) opts.cb({ err = "boom " .. source, ex = "clojure.lang.ExceptionInfo" }) end)
      conjure.navigation_context_for_source(
        source,
        1,
        1,
        { defrule = "rule" },
        function(result, err) got = { result = result, err = err } end,
        { transport = "nrepl" }
      )
      assert.is_nil(got.result)
      assert.truthy(got.err:find("source request failed", 1, true))
      assert.is_nil(got.err:find(source, 1, true))
      assert.truthy(conjure.last_error.code:find("redacted", 1, true))
      assert.is_nil(conjure.last_error.code:find(source, 1, true))
      assert.is_nil(conjure.last_error.err:find(source, 1, true))
    end)
  end)

  it("redacts a synchronous eval throw from debug output and errors", function()
    local source = "TOP-SECRET-SOURCE"
    local logs = {}
    local got
    with_restore(conjure, "debug_log", function(msg) logs[#logs + 1] = msg end, function()
      with_restore(conjure, "last_error", nil, function()
        stub_eval(function() error(source) end)
        conjure.navigation_context_for_source(
          source,
          1,
          1,
          { defrule = "rule" },
          function(result, err) got = { result = result, err = err } end,
          { transport = "nrepl" }
        )
        assert.truthy(conjure.last_error.code:find("redacted", 1, true))
        assert.is_nil(conjure.last_error.code:find(source, 1, true))
        assert.is_nil(conjure.last_error.err:find(source, 1, true))
      end)
    end)
    assert.is_nil(got.result)
    assert.truthy(got.err:find("source request could not run", 1, true))
    assert.is_nil(got.err:find(source, 1, true))
    for _, line in ipairs(logs) do
      assert.is_nil(line:find(source, 1, true))
    end
  end)
end)

describe("conjure.bb_navigation_context", function()
  it("passes the request on stdin and keeps it out of argv and debug output", function()
    local request = conjure.navigation_context_request("TOP-SECRET-SOURCE", 2, 3, { defrule = "rule" })
    local captured = {}
    local logs = {}
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(conjure, "debug_log", function(msg) logs[#logs + 1] = msg end, function()
          with_restore(vim, "system", function(cmd, opts, on_exit)
            captured.cmd = cmd
            captured.opts = opts
            captured.on_exit = on_exit
            return {}
          end, function()
            conjure.bb_navigation_context(request, function() end)
          end)
        end)
      end)
    end)
    assert.are.same({ "bb", "/p/editor-client.bb", "--navigation-context" }, captured.cmd)
    assert.are.same(true, captured.opts.text)
    assert.are.same(request, captured.opts.stdin)
    for _, line in ipairs(logs) do
      assert.is_nil(line:find("TOP-SECRET-SOURCE", 1, true))
    end
  end)

  it("decodes the small response", function()
    local got
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(vim, "system", function(_cmd, _opts, on_exit)
          on_exit({
            code = 0,
            stdout = '{:production "ns/rule" :kind :rule :side :lhs :token "Application"}',
            stderr = "",
          })
          return {}
        end, function()
          conjure.bb_navigation_context('{:source ""}', function(result, err) got = { result = result, err = err } end)
        end)
      end)
    end)
    vim.wait(1000, function() return got ~= nil end, 10)
    assert.is_nil(got.err)
    assert.are.same("ns/rule", got.result.production)
    assert.are.same("Application", got.result.token)
  end)

  it("reports invalid response EDN", function()
    local got
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(vim, "system", function(_cmd, _opts, on_exit)
          on_exit({ code = 0, stdout = "{:broken", stderr = "" })
          return {}
        end, function()
          conjure.bb_navigation_context('{:source ""}', function(result, err) got = { result = result, err = err } end)
        end)
      end)
    end)
    vim.wait(1000, function() return got ~= nil end, 10)
    assert.is_nil(got.result)
    assert.truthy(got.err:find("invalid EDN", 1, true))
  end)

  it("reports a spawn failure", function()
    local got
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(vim, "system", function() error("spawn failed") end, function()
          conjure.bb_navigation_context('{:source ""}', function(result, err) got = { result = result, err = err } end)
        end)
      end)
    end)
    assert.is_nil(got.result)
    assert.truthy(got.err:find("spawn failed", 1, true))
  end)

  it("reports a non-zero exit without the request", function()
    local got
    local request = conjure.navigation_context_request("TOP-SECRET-SOURCE", 1, 1, {})
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(vim, "system", function(_cmd, _opts, on_exit)
          on_exit({ code = 3, stdout = "", stderr = "boom" })
          return {}
        end, function()
          conjure.bb_navigation_context(request, function(result, err) got = { result = result, err = err } end)
        end)
      end)
    end)
    vim.wait(1000, function() return got ~= nil end, 10)
    assert.is_nil(got.result)
    assert.truthy(got.err:find("exit 3", 1, true))
    assert.is_nil(got.err:find("TOP-SECRET-SOURCE", 1, true))
  end)
end)

describe("conjure.bb_navigation_context integration", function()
  it("answers a real 10K-line request through bb", function()
    if vim.fn.executable("bb") ~= 1 then
      pending("bb not on PATH")
      return
    end
    local filler_lines = 10000
    local filler = {}
    for i = 1, filler_lines do
      filler[i] = ";; filler line " .. i
    end
    local source = table.concat({
      "(ns big.ns (:require [clara.rules :refer [defrule insert!]]))",
      table.concat(filler, "\n"),
      "(r/defrule target-rule",
      "  [?x <- Application]",
      "  => (insert! ?x))",
      ';; hostile "quote" \\ backslash tab\t ctrl\1 日本語 😀',
      "",
    }, "\n")
    local request = conjure.navigation_context_request(source, filler_lines + 3, 10, { defrule = "rule" })
    local got
    conjure.bb_navigation_context(request, function(result, err) got = { result = result, err = err } end)
    vim.wait(30000, function() return got ~= nil end, 50)
    assert.is_not_nil(got, "bb navigation-context timed out")
    assert.is_nil(got.err)
    assert.are.same("big.ns/target-rule", got.result.production)
    assert.are.same("Application", got.result.token)
    assert.are.same("lhs", got.result.side)
  end)

  it("smoke: offline navigate and cursor-provenance run end-to-end through real bb --navigation-context", function()
    if vim.fn.executable("bb") ~= 1 then
      pending("bb not on PATH")
      return
    end
    local buf = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_set_current_buf(buf)
    local lines = {
      "(ns my.ns",
      "  (:require [clara.rules :as r]))",
      "",
      ";; 日本語 😀 e\204\129",
      "(r/defrule target-rule",
      "  [?t <- ::thing]",
      "  => (println ?t))",
    }
    vim.api.nvim_buf_set_lines(buf, 0, -1, false, lines)
    local byte_col = lines[6]:find("::thing", 1, true) - 1
    vim.api.nvim_win_set_cursor(0, { 6, byte_col })

    local nav_input, prov_input, prov_opts
    with_restore(vim.g, "clara_explorer_transport", "auto", function()
      with_restore(conjure, "connected", function() return false end, function()
        with_restore(conjure, "bb_selection", function(cb) cb("{sel}") end, function()
          with_restore(conjure, "bb_eval", function(_sel, input, cb)
            nav_input = input
            cb({ error = "done" }, nil)
          end, function()
            with_restore(provenance, "open_root", function(input, _origin, opts)
              prov_input = input
              prov_opts = opts
            end, function()
              with_restore(vim, "notify", function() end, function()
                init.navigate("lhs")
                vim.wait(10000, function() return nav_input ~= nil end, 25)
                provenance.open("producer")
                vim.wait(10000, function() return prov_input ~= nil end, 25)
              end)
            end)
          end)
        end)
      end)
    end)

    assert.is_not_nil(nav_input, "bb navigate timed out")
    assert.truthy(nav_input:find(':production "my.ns/target-rule"', 1, true))
    assert.truthy(nav_input:find(':token "::thing"', 1, true))
    assert.truthy(nav_input:find(':ns-form "(ns my.ns\\n  (:require [clara.rules :as r]))"', 1, true))
    assert.is_not_nil(prov_input, "bb provenance timed out")
    assert.are.same("my.ns/target-rule", prov_input.node.input.production)
    assert.are.same("lhs", prov_input.node.input.side)
    assert.are.same("::thing", prov_input.node.input.token)
    assert.are.same("(ns my.ns\n  (:require [clara.rules :as r]))", prov_input.node.input.ns_form)
    assert.are.same({ transport = "bb" }, prov_opts)
    vim.api.nvim_buf_delete(buf, { force = true })
  end)
end)

describe("conjure.production_position", function()
  it("encodes request EDN and chunked nREPL code", function()
    local source = 'quote" backslash\\ newline\n日本語 😀'
    local req = conjure.production_position_request(source, "my.ns/my-rule", { zeta = "rule", alpha = "query" })
    local decoded, err = edn.decode(req)
    assert.is_nil(err)
    assert.are.same(source, decoded.source)
    assert.are.same("my.ns/my-rule", decoded.production)
    assert.are.same({ alpha = "query", zeta = "rule" }, decoded["production-macros"])
    assert.truthy(req:find('{"alpha" :query "zeta" :rule}', 1, true))

    local code = conjure.production_position_code('a"b', "my.ns/my-rule", { defrule = "rule" })
    assert.truthy(code:find("clara.explorer.server.editor.client/production-position", 1, true))
    assert.truthy(code:find(':source (str "a\\"b") :production "my.ns/my-rule"', 1, true))
  end)

  it("passes bb --production-position on stdin and keeps source out of argv and logs", function()
    local request = conjure.production_position_request("TOP-SECRET-SOURCE", "ns/r", { defrule = "rule" })
    local captured, logs = {}, {}
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(conjure, "debug_log", function(msg) logs[#logs + 1] = msg end, function()
          with_restore(vim, "system", function(cmd, opts, on_exit)
            captured.cmd = cmd
            captured.opts = opts
            on_exit({ code = 0, stdout = "{:line 7 :column 3}", stderr = "" })
            return {}
          end, function()
            conjure.bb_production_position(
              request,
              function(result, err) captured.got = { result = result, err = err } end
            )
          end)
        end)
      end)
    end)
    vim.wait(1000, function() return captured.got ~= nil end, 10)
    assert.are.same({ "bb", "/p/editor-client.bb", "--production-position" }, captured.cmd)
    assert.are.same(request, captured.opts.stdin)
    assert.is_nil(captured.got.err)
    assert.are.same({ line = 7, column = 3 }, captured.got.result)
    for _, line in ipairs(logs) do
      assert.is_nil(line:find("TOP-SECRET-SOURCE", 1, true))
    end
  end)

  it("dispatches to bb and nrepl, maps error codes, and redacts nrepl failures", function()
    local got
    with_restore(conjure, "bb_production_position", function(_req, cb) cb({ line = 4, column = 2 }, nil) end, function()
      conjure.production_position(
        "(defrule r)",
        "ns/r",
        function(pos, err, code) got = { pos = pos, err = err, code = code } end,
        { transport = "bb" }
      )
    end)
    assert.are.same({ line = 4, column = 2 }, got.pos)
    assert.is_nil(got.err)
    assert.is_nil(got.code)

    for code, expected in pairs({
      ["not-found"] = "not found",
      ["unreadable-source"] = "could not be read",
      ["production-position-failed"] = "production-position failed",
    }) do
      with_restore(conjure, "bb_production_position", function(_req, cb) cb({ error = code }, nil) end, function()
        conjure.production_position(
          "(defrule r)",
          "ns/r",
          function(pos, err, err_code) got = { pos = pos, err = err, code = err_code } end,
          { transport = "bb" }
        )
      end)
      assert.is_nil(got.pos)
      assert.are.same(code, got.code)
      assert.truthy(got.err:find(expected, 1, true), code)
    end

    local secret = "TOP-SECRET-SOURCE"
    with_restore(conjure, "last_error", nil, function()
      stub_eval(function(opts) opts.cb({ err = "boom " .. secret, ex = "clojure.lang.ExceptionInfo" }) end)
      conjure.production_position(
        secret,
        "ns/r",
        function(pos, err) got = { pos = pos, err = err } end,
        { transport = "nrepl" }
      )
      assert.is_nil(got.pos)
      assert.truthy(got.err:find("source request failed", 1, true))
      assert.is_nil(got.err:find(secret, 1, true))
      assert.is_nil(conjure.last_error.code:find(secret, 1, true))
      assert.is_nil(conjure.last_error.err:find(secret, 1, true))
    end)
  end)

  it("answers a real 10K-line request through bb --production-position", function()
    if vim.fn.executable("bb") ~= 1 then
      pending("bb not on PATH")
      return
    end
    local filler_lines = 10000
    local filler = {}
    for i = 1, filler_lines do
      filler[i] = ";; filler line " .. i
    end
    local source = table.concat({
      "(ns big.ns)",
      table.concat(filler, "\n"),
      '  (let [x "日本語 😀"] (r/defrule target-rule [A] => 1))',
    }, "\n")
    local got
    conjure.production_position(
      source,
      "big.ns/target-rule",
      function(pos, err, code) got = { pos = pos, err = err, code = code } end,
      { transport = "bb", macros = { defrule = "rule" } }
    )
    vim.wait(30000, function() return got ~= nil end, 50)
    assert.is_not_nil(got, "bb production-position timed out")
    assert.is_nil(got.err)
    assert.is_nil(got.code)
    assert.are.same({ line = filler_lines + 2, column = 20 }, got.pos)
  end)
end)

describe("conjure.locate_production", function()
  it("encodes roots, optional skip_directories, and nREPL code", function()
    local req_default = conjure.locate_production_request({ "/a/", "/b" }, "my.ns", "my.ns/r", { defrule = "rule" })
    local decoded, err = edn.decode(req_default)
    assert.is_nil(err)
    assert.are.same({ "/a", "/b" }, decoded.roots)
    assert.are.same("my.ns", decoded.ns)
    assert.are.same("my.ns/r", decoded.production)
    assert.is_nil(decoded["skip-directories"])

    local req_empty_skip = conjure.locate_production_request({ "/a" }, "my.ns", "my.ns/r", { defrule = "rule" }, {})
    assert.truthy(req_empty_skip:find(":skip-directories []", 1, true))

    local code = conjure.locate_production_code({ "/a" }, "my.ns", "my.ns/r", { defrule = "rule" }, { "target" })
    assert.truthy(code:find("clara.explorer.server.editor.client/locate-production", 1, true))
    assert.truthy(code:find(':skip-directories ["target"]', 1, true))
  end)

  it("dispatches to bb stdin and nREPL", function()
    local captured, got
    with_restore(conjure, "bb_script", function() return "/p/editor-client.bb" end, function()
      with_restore(vim.fn, "filereadable", function() return 1 end, function()
        with_restore(vim, "system", function(cmd, opts, on_exit)
          captured = { cmd = cmd, opts = opts }
          on_exit({ code = 0, stdout = '{:file "/a/my/ns.clj" :line 5 :column 3}', stderr = "" })
          return {}
        end, function()
          conjure.locate_production(
            { "/a" },
            "my.ns",
            "my.ns/r",
            function(found, err, code) got = { found = found, err = err, code = code } end,
            { transport = "bb" }
          )
        end)
      end)
    end)
    vim.wait(1000, function() return got ~= nil end, 10)
    assert.are.same({ "bb", "/p/editor-client.bb", "--locate-production" }, captured.cmd)
    assert.truthy(captured.opts.stdin:find(':production "my.ns/r"', 1, true))
    assert.are.same({ file = "/a/my/ns.clj", line = 5, column = 3 }, got.found)

    local nrepl_got
    stub_eval(function(opts)
      assert.truthy(opts.code:find("client/locate-production", 1, true))
      opts["on-result"]('{:file "/a/my/ns.clj" :position-error :not-found}')
    end)
    conjure.locate_production(
      { "/a" },
      "my.ns",
      "my.ns/r",
      function(found, err, code) nrepl_got = { found = found, err = err, code = code } end,
      { transport = "nrepl" }
    )
    assert.are.same({ file = "/a/my/ns.clj", position_error = "not-found" }, nrepl_got.found)
    assert.is_nil(nrepl_got.err)
    assert.is_nil(nrepl_got.code)
  end)
end)
