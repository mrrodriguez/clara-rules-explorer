--- Tier 2: jump module — locate (REPL → open buffer → source roots) and the show
-- step (shared production-position lookup, jump-list push, window choice,
-- code-point column placement, zero side effects on miss). Fixtures are written
-- under `target/` so `make clean` removes them.

local conjure = require("clara-explorer.conjure")
local jump = require("clara-explorer.jump")

local function with_restore(tbl, key, stub, fn)
  local orig = tbl[key]
  tbl[key] = stub
  local ok, err = pcall(fn)
  tbl[key] = orig
  assert(ok, err)
end

--- An absolute scratch directory under the plugin's `target/`, emptied first so
-- a repeated run cannot see a previous run's fixtures.
local function scratch(name)
  local dir = vim.fs.normalize(vim.fn.getcwd() .. "/target/provenance-spec/" .. name)
  vim.fn.delete(dir, "rf")
  vim.fn.mkdir(dir, "p")
  return dir
end

--- Write LINES to PATH (creating parent directories) and return PATH.
local function write_file(path, lines)
  vim.fn.mkdir(vim.fn.fnamemodify(path, ":h"), "p")
  vim.fn.writefile(lines, path)
  return path
end

--- A decoded `{:file … :line …}` answer, as the source-location form prints it.
local function loc_answer(file, line)
  local parts = { ":file " .. conjure.edn_string(file) }
  if line then parts[#parts + 1] = (":line %d"):format(line) end
  return "{" .. table.concat(parts, " ") .. "}"
end

--- A loaded buffer visiting PATH with LINES, without reading PATH from disk.
local function buffer_visiting(path, lines)
  local buf = vim.api.nvim_create_buf(false, true)
  vim.api.nvim_buf_set_name(buf, path)
  vim.api.nvim_buf_set_lines(buf, 0, -1, false, lines)
  return buf
end

--- Run `jump.locate` with an injected eval and return `location, reason`.
local function locate(target, eval_edn, extra_opts)
  local location, reason
  local done = false
  local opts = vim.tbl_extend("force", { eval_edn = eval_edn }, extra_opts or {})
  jump.locate(target, opts, function(loc, why)
    location, reason = loc, why
    done = true
  end)
  vim.wait(10000, function() return done end, 25)
  assert.is_true(done, "jump.locate timed out")
  return location, reason
end

describe("jump.source_loc_code", function()
  it("asks for the var metadata first, then the munged resources", function()
    local code = jump.source_loc_code("my.ns-with-hyphens", "my.ns-with-hyphens/my-rule")
    assert.truthy(code:find("(meta (resolve name))", 1, true))
    assert.truthy(code:find('"my.ns-with-hyphens/my-rule"', 1, true))
    assert.truthy(code:find("(munge ", 1, true))
    assert.truthy(code:find('"my.ns-with-hyphens"', 1, true))
    assert.truthy(code:find('".clj"', 1, true))
    assert.truthy(code:find('".cljc"', 1, true))
    assert.truthy(code:find("{:file u :line (:line m)}", 1, true))
    assert.truthy(code:find('(clojure.string/starts-with? f "/")', 1, true))
    assert.truthy(code:find('(str "file:" f)', 1, true))
  end)
end)

describe("jump.ns_name_from_text", function()
  it(
    "reads a plain ns form",
    function() assert.are.same("my.ns", jump.ns_name_from_text("(ns my.ns\n  (:require [x]))")) end
  )

  it("skips ^ metadata, including a map", function()
    assert.are.same("my.ns", jump.ns_name_from_text("(ns ^:no-doc my.ns)"))
    assert.are.same("my.ns", jump.ns_name_from_text('(ns ^{:doc "a; b"} my.ns)'))
    assert.are.same("my.ns", jump.ns_name_from_text("(ns ^:a ^:b my.ns)"))
  end)

  it(
    "ignores a commented-out ns form",
    function() assert.are.same("my.ns", jump.ns_name_from_text(";; (ns old.ns)\n(ns my.ns)")) end
  )

  it(
    "reads a `clojure.core/ns` form",
    function() assert.are.same("my.ns", jump.ns_name_from_text("(clojure.core/ns my.ns)")) end
  )

  it("returns nil when there is no ns form", function()
    assert.is_nil(jump.ns_name_from_text("(+ 1 2)"))
    assert.is_nil(jump.ns_name_from_text(nil))
  end)
end)

describe("jump.locate", function()
  it("J1 trusts the loaded var's file and line off the classpath", function()
    local dir = scratch("j1")
    local file = write_file(dir .. "/src/my/ns.clj", { "(ns my.ns)", "(r/defrule my-rule [A] => 1)" })
    local location = locate(
      { name = "my.ns/my-rule", ns = "my.ns" },
      function(opts) opts.on_value(loc_answer("file:" .. file, 2)) end
    )
    assert.are.same({ path = "file:" .. file, line = 2 }, location)
  end)

  it("J2 passes the reported line through; show decides whether to trust it", function()
    local dir = scratch("j2")
    local file = write_file(dir .. "/src/my/ns.clj", { "(ns my.ns)", "(r/defrule my-rule [A] => 1)" })
    local location = locate(
      { name = "my.ns/my-rule", ns = "my.ns" },
      function(opts) opts.on_value(loc_answer(file, 9)) end
    )
    assert.are.same({ path = file, line = 9 }, location)
  end)

  it("skips the REPL without a Conjure connection instead of waiting on it", function()
    local root = scratch("no-conn/roots")
    local file = write_file(root .. "/repo/src/my/ns.clj", { "(ns my.ns)", "(r/defrule my-rule [A] => 1)" })
    local evaluated = false
    local location, reason
    with_restore(conjure, "connected", function() return false end, function()
      with_restore(conjure, "eval_edn", function() evaluated = true end, function()
        with_restore(conjure, "locate_production", function(roots, ns, prod, cb)
          assert.are.same({ root }, roots)
          assert.are.same("my.ns", ns)
          assert.are.same("my.ns/my-rule", prod)
          cb({ file = file, line = 2, column = 1 }, nil, nil)
        end, function()
          with_restore(vim.g, "clara_explorer_source_roots", { root }, function()
            jump.locate({ name = "my.ns/my-rule", ns = "my.ns" }, {}, function(loc, why)
              location, reason = loc, why
            end)
          end)
        end)
      end)
    end)
    assert.is_false(evaluated)
    assert.is_nil(reason)
    assert.are.same({ path = file, line = 2, column = 1 }, location)
  end)

  it("offline, derives the default source root from the origin buffer's project", function()
    local root = scratch("offline-root/checkouts")
    local project = root .. "/project-a"
    write_file(project .. "/deps.edn", { "{:deps {}}" })
    local origin_path = write_file(project .. "/src/other_app/core.clj", { "(ns other-app.core)" })
    local target_path = write_file(project .. "/src/my_app/rules.clj", {
      "(ns my-app.rules)",
      "(r/defrule my-rule [A] => 1)",
    })
    local target = { name = "my-app.rules/my-rule", ns = "my-app.rules" }
    -- The origin visits a *different* file, so the open-buffer step cannot answer
    -- and the source-root lookup has to receive the origin project's parent dir.
    local origin = buffer_visiting(origin_path, { "(ns other-app.core)" })
    vim.api.nvim_set_current_buf(origin)
    local seen_roots = {}
    with_restore(conjure, "connected", function() return false end, function()
      with_restore(vim.g, "clara_explorer_source_roots", nil, function()
        with_restore(jump, "project_dir_cache", nil, function()
          with_restore(conjure, "locate_production", function(roots, _ns, _prod, cb)
            seen_roots[#seen_roots + 1] = roots
            cb({ file = target_path, line = 2, column = 1 }, nil, nil)
          end, function()
            local location, reason
            jump.locate(target, {}, function(loc, why)
              location, reason = loc, why
            end)
            assert.is_nil(reason)
            assert.are.same({ path = target_path, line = 2, column = 1 }, location)
            local explicit
            jump.locate(target, { origin_bufnr = origin }, function(loc) explicit = loc end)
            assert.are.same(
              { path = target_path, line = 2, column = 1 },
              explicit,
              "an explicit origin answers the same"
            )
          end)
        end)
      end)
    end)
    assert.are.same({ root }, seen_roots[1])
    assert.are.same({ root }, seen_roots[2])
    vim.api.nvim_buf_delete(origin, { force = true })
  end)

  it("J3 uses an open buffer whose ns form names the namespace when the REPL fails", function()
    local dir = scratch("j3")
    local path = write_file(dir .. "/src/my/ns.clj", { "(ns my.ns)" })
    local buf = buffer_visiting(path, { "(ns my.ns)", "(r/defrule my-rule [A] => 1)" })
    local location = locate({ name = "my.ns/my-rule", ns = "my.ns" }, function(opts) opts.on_error("no repl") end)
    vim.api.nvim_buf_delete(buf, { force = true })
    assert.are.same({ path = path }, location)
  end)

  it("refuses an empty or buffer-name file answer", function()
    local buf = buffer_visiting(scratch("j3b") .. "/other.ns.clj", { "(ns other.ns)" })
    local location = locate(
      { name = "other.ns/a-rule", ns = "other.ns" },
      function(opts) opts.on_value('{:file ""}') end
    )
    vim.api.nvim_buf_delete(buf, { force = true })
    assert.are.same({ path = scratch("j3b") .. "/other.ns.clj" }, location)
  end)

  it("J4 locates through real bb --locate-production, skipping build dirs and wrong ns", function()
    if vim.fn.executable("bb") ~= 1 then
      pending("bb not on PATH")
      return
    end
    local root = scratch("j4/roots")
    write_file(root .. "/a-wrong/src/my/ns.clj", { "(ns other.ns)", "(r/defrule my-rule [A] => 1)" })
    local shallow = write_file(root .. "/two/src/my/ns.clj", { "(ns my.ns)", "  (r/defrule my-rule [A] => 1)" })
    write_file(root .. "/one/modules/rules/src/main/clojure/my/ns.clj", { "(ns my.ns)" })
    write_file(root .. "/node_modules/src/my/ns.clj", { "(ns my.ns)" })
    write_file(root .. "/out/src/my/ns.clj", { "(ns my.ns)" })
    write_file(root .. "/target/src/my/ns.clj", { "(ns my.ns)" })
    write_file(root .. "/.hidden/src/my/ns.clj", { "(ns my.ns)" })

    with_restore(vim.g, "clara_explorer_source_roots", { root }, function()
      local location = locate(
        { name = "my.ns/my-rule", ns = "my.ns" },
        function(opts) opts.on_error("no repl") end,
        { transport = "bb" }
      )
      assert.are.same({ path = shallow, line = 2, column = 3 }, location)
    end)
  end)

  it("J4 forwards configured skip_directories (including empty {}) to locate_production", function()
    local root = scratch("j4-skip")
    local built = write_file(root .. "/repo/target/my/ns.clj", { "(ns my.ns)", "(r/defrule my-rule [A] => 1)" })
    local seen_skips = {}
    with_restore(vim.g, "clara_explorer_source_roots", { root }, function()
      with_restore(conjure, "locate_production", function(_roots, _ns, _prod, cb, opts)
        seen_skips[#seen_skips + 1] = opts.skip_directories == nil and "nil" or opts.skip_directories
        cb({ file = built, line = 2, column = 1 }, nil, nil)
      end, function()
        with_restore(vim.g, "clara_explorer_source_roots_skip_directories", nil, function()
          locate({ name = "my.ns/my-rule", ns = "my.ns" }, function(opts) opts.on_error("no repl") end)
        end)
        with_restore(vim.g, "clara_explorer_source_roots_skip_directories", {}, function()
          locate({ name = "my.ns/my-rule", ns = "my.ns" }, function(opts) opts.on_error("no repl") end)
        end)
      end)
    end)
    assert.are.same("nil", seen_skips[1])
    assert.are.same({}, seen_skips[2])
  end)

  it("J6 reports the remedy and finds nothing", function()
    with_restore(vim.g, "clara_explorer_source_roots", { scratch("j6/empty") }, function()
      with_restore(
        conjure,
        "locate_production",
        function(_roots, _ns, _prod, cb) cb(nil, nil, "not-found") end,
        function()
          local location, reason = locate(
            { name = "no.such.ns/a-rule", ns = "no.such.ns" },
            function(opts) opts.on_error("no repl") end
          )
          assert.is_nil(location)
          assert.truthy(reason:find("g:clara_explorer_source_roots", 1, true))
          assert.truthy(reason:find("(no repl)", 1, true))
        end
      )
    end)
  end)

  it("reports a missing target", function()
    local _, reason = locate(nil, function() end)
    assert.truthy(reason:find("cannot resolve source", 1, true))
  end)
end)

describe("jump.project_dir", function()
  it("offline, falls back to the origin buffer's project root, even for a named non-file buffer", function()
    local project = scratch("project-dir/proj")
    write_file(project .. "/deps.edn", { "{:deps {}}" })
    local path = write_file(project .. "/src/my/ns.clj", { "(ns my.ns)" })
    local buf = buffer_visiting(path, { "(ns my.ns)" })
    -- `buffer_visiting` makes a `nofile` buffer.  `vim.fs.root` answers the
    -- process cwd for such a buffer, so its own path has to be used.
    assert.are.same("nofile", vim.bo[buf].buftype)
    with_restore(jump, "project_dir_cache", nil, function()
      local got
      jump.project_dir(buf, function(opts) opts.on_error("no repl") end, function(dir) got = dir end)
      assert.are.same(project, got)
    end)
    vim.api.nvim_buf_delete(buf, { force = true })
  end)

  it("returns nil for unnamed and URI buffers instead of resolving against process cwd", function()
    local names = { "", "clara-explorer://provenance", "zipfile:///repo/lib.jar::my/ns.clj", "term://.//1:sh" }
    for _, name in ipairs(names) do
      local buf = vim.api.nvim_create_buf(false, true)
      if name ~= "" then vim.api.nvim_buf_set_name(buf, name) end
      with_restore(jump, "project_dir_cache", nil, function()
        local got = "unset"
        jump.project_dir(buf, function(opts) opts.on_error("no repl") end, function(dir) got = dir end)
        assert.is_nil(got, name)
      end)
      vim.api.nvim_buf_delete(buf, { force = true })
    end
  end)

  it("caches the REPL's answer while connected, and ignores a stale cache once disconnected", function()
    local project = scratch("project-dir/offline-after-cache")
    write_file(project .. "/deps.edn", { "{:deps {}}" })
    local path = write_file(project .. "/src/my/ns.clj", { "(ns my.ns)" })
    local buf = buffer_visiting(path, { "(ns my.ns)" })
    local asked = 0
    with_restore(jump, "project_dir_cache", nil, function()
      with_restore(conjure, "connected", function() return true end, function()
        jump.project_dir(0, function(opts)
          asked = asked + 1
          opts.on_value([["/repl/project"]])
        end, function(dir) assert.are.same("/repl/project", dir) end)
        jump.project_dir(
          0,
          function() error("must use the cache") end,
          function(dir) assert.are.same("/repl/project", dir) end
        )
      end)
      with_restore(conjure, "connected", function() return false end, function()
        local offline_dir
        jump.project_dir(buf, function(opts) opts.on_error("no repl") end, function(dir) offline_dir = dir end)
        assert.are.same(project, offline_dir)
      end)
    end)
    assert.are.same(1, asked)
    vim.api.nvim_buf_delete(buf, { force = true })
  end)
end)

describe("jump.source_roots", function()
  it("J5 defaults to the parent of the REPL's project directory", function()
    with_restore(vim.g, "clara_explorer_source_roots", nil, function()
      assert.are.same({ "/a/b" }, jump.source_roots("/a/b/project"))
      assert.are.same({}, jump.source_roots(nil))
    end)
  end)

  it("J5 a configured list replaces the default", function()
    with_restore(
      vim.g,
      "clara_explorer_source_roots",
      { "/x", "/y" },
      function() assert.are.same({ "/x", "/y" }, jump.source_roots("/a/b/project")) end
    )
  end)
end)

describe("jump.jump", function()
  it("routes var-backed targets to Conjure def-str", function()
    local got
    with_restore(package.loaded, "conjure.client.clojure.nrepl.action", {
      ["def-str"] = function(opts) got = opts end,
    }, function()
      with_restore(
        jump,
        "push_jump",
        function() end,
        function() jump.jump({ name = "my.ns/my-rule", source = { ["var?"] = true } }, { caller_ns = "my.ns" }) end
      )
    end)
    assert.are.same("my.ns/my-rule", got.code)
    assert.are.same("my.ns", got.context)
  end)

  it("locates a non-var target before showing it", function()
    local located, shown
    with_restore(jump, "locate", function(target, _, cb)
      located = target
      cb({ path = "/repo/src/my/ns.clj" })
    end, function()
      with_restore(
        jump,
        "show",
        function(location) shown = location end,
        function() jump.jump({ name = "my.ns/my-rule", ns = "my.ns", source = { ["var?"] = false } }) end
      )
    end)
    assert.are.same("my.ns/my-rule", located.name)
    assert.are.same("/repo/src/my/ns.clj", shown.path)
  end)

  it("J6 notifies and shows nothing when the target cannot be located", function()
    local notified, shown = nil, false
    with_restore(jump, "locate", function(_, _, cb) cb(nil, "cannot locate my.ns") end, function()
      with_restore(jump, "show", function() shown = true end, function()
        with_restore(
          vim,
          "notify",
          function(msg) notified = msg end,
          function() jump.jump({ name = "my.ns/my-rule", ns = "my.ns", source = { ["var?"] = false } }) end
        )
      end)
    end)
    assert.is_false(shown)
    assert.are.same("cannot locate my.ns", notified)
  end)
end)

describe("jump.show", function()
  --- Two windows: the first visits A, the second (current) visits B.
  local function two_windows(name)
    local dir = scratch(name)
    local a = write_file(dir .. "/a.clj", { "(ns a)", "(r/defrule rule-a [A] => 1)" })
    local b = write_file(dir .. "/b.clj", { "(ns b)" })
    vim.cmd("only")
    vim.cmd.edit(a)
    local win_a = vim.api.nvim_get_current_win()
    vim.cmd("vsplit " .. b)
    return a, win_a
  end

  local function with_position(pos, err, err_code, fn)
    with_restore(conjure, "production_position", function(_source, _production, cb) cb(pos, err, err_code) end, fn)
  end

  it("J7 prefers the window already showing the file", function()
    local a, win_a = two_windows("j7")
    with_position({ line = 2, column = 1 }, nil, nil, function()
      with_restore(
        vim,
        "notify",
        function() end,
        function() jump.show({ path = a }, { name = "a/rule-a", ns = "a" }) end
      )
    end)
    assert.are.same(win_a, vim.api.nvim_get_current_win())
    assert.are.same({ 2, 0 }, vim.api.nvim_win_get_cursor(0))
    vim.cmd("only")
  end)

  it("opens an unvisited file in the current window unless keep_window preserves a split", function()
    local a, win_a = two_windows("j-split")
    local win_b = vim.api.nvim_get_current_win()
    local extra = scratch("j-split-targets")
    local c = write_file(extra .. "/c.clj", { "(ns c)", "(r/defrule rule-c [A] => 1)" })
    with_position({ line = 2, column = 1 }, nil, nil, function()
      with_restore(
        vim,
        "notify",
        function() end,
        function() jump.show({ path = c }, { name = "c/rule-c", ns = "c" }) end
      )
    end)
    assert.are.same(win_b, vim.api.nvim_get_current_win(), "navigate stays in the current split")
    assert.are.same(a, vim.api.nvim_buf_get_name(vim.api.nvim_win_get_buf(win_a)), "neighbor split is untouched")

    local d = write_file(extra .. "/d.clj", { "(ns d)", "(r/defrule rule-d [A] => 1)" })
    with_position({ line = 2, column = 1 }, nil, nil, function()
      with_restore(
        vim,
        "notify",
        function() end,
        function() jump.show({ path = d }, { name = "d/rule-d", ns = "d" }, { keep_window = true }) end
      )
    end)
    assert.are.same(win_a, vim.api.nvim_get_current_win(), "keep_window opens in the previous window")
    assert.are.same(c, vim.api.nvim_buf_get_name(vim.api.nvim_win_get_buf(win_b)), "the view split stays in place")
    vim.cmd("only")
  end)

  it("lands on the exact code-point column after multibyte, astral, and combining text", function()
    local dir = scratch("j-multibyte")
    local line2 = '  (let [s "日本語 😀 e\204\129"] (r/defrule rule-a [A] => 1))'
    local file = write_file(dir .. "/a.clj", { "(ns a)", line2 })
    local expected_byte_col = line2:find("(r/defrule", 1, true) - 1
    local expected_cp_col = conjure.byte_col_to_column(line2, expected_byte_col)
    vim.cmd("only")
    with_position({ line = 2, column = expected_cp_col }, nil, nil, function()
      with_restore(
        vim,
        "notify",
        function() end,
        function() jump.show({ path = file }, { name = "a/rule-a", ns = "a" }) end
      )
    end)
    assert.are.same({ 2, expected_byte_col }, vim.api.nvim_win_get_cursor(0))
    vim.cmd("only")
  end)

  it("leaves windows, cursor, and jump history untouched when the production is not found", function()
    local a = two_windows("j-miss")
    local win_b = vim.api.nvim_get_current_win()
    vim.api.nvim_win_set_cursor(0, { 1, 3 })
    local notified, pushed = nil, false
    with_position(nil, "clara-explorer: production not found", "not-found", function()
      with_restore(jump, "push_jump", function() pushed = true end, function()
        with_restore(
          vim,
          "notify",
          function(msg) notified = msg end,
          function() jump.show({ path = a }, { name = "a/missing", ns = "a" }) end
        )
      end)
    end)
    assert.is_false(pushed)
    assert.are.same(win_b, vim.api.nvim_get_current_win())
    assert.are.same({ 1, 3 }, vim.api.nvim_win_get_cursor(0))
    assert.truthy(notified:find("not found", 1, true))
    vim.cmd("only")
  end)

  it("J8 pushes the jump before changing windows", function()
    local a, win_a = two_windows("j8")
    local origin = vim.api.nvim_get_current_win()
    local pushed_win
    with_position({ line = 2, column = 1 }, nil, nil, function()
      with_restore(jump, "push_jump", function() pushed_win = vim.api.nvim_get_current_win() end, function()
        with_restore(
          vim,
          "notify",
          function() end,
          function() jump.show({ path = a }, { name = "a/rule-a", ns = "a" }) end
        )
      end)
    end)
    assert.are.same(origin, pushed_win)
    assert.are.same(win_a, vim.api.nvim_get_current_win())
    vim.cmd("only")
  end)

  it("J9 refuses an unopenable located path before any side effect", function()
    local dir = scratch("j9")
    local b = write_file(dir .. "/b.clj", { "(ns b)" })
    vim.cmd("only")
    vim.cmd.edit(b)
    local origin = vim.api.nvim_get_current_win()
    local missing = dir .. "/missing/my/ns.clj"
    for _, path in ipairs({ missing, "src/my/ns.clj", "resource:my/ns.clj" }) do
      local notified, pushed, looked_up = nil, false, false
      with_restore(conjure, "production_position", function() looked_up = true end, function()
        with_restore(jump, "push_jump", function() pushed = true end, function()
          with_restore(
            vim,
            "notify",
            function(msg) notified = msg end,
            function() jump.show({ path = path, line = 3 }, { name = "my.ns/a-rule", ns = "my.ns" }) end
          )
        end)
      end)
      assert.is_false(looked_up, path)
      assert.is_false(pushed, path)
      assert.are.same(origin, vim.api.nvim_get_current_win(), path)
      assert.truthy(notified:find("cannot open", 1, true), path)
    end
    -- A located-but-missing absolute path must not leave a new empty buffer.
    assert.are.same(-1, vim.fn.bufnr(missing))
    vim.cmd("only")
  end)

  it("sends the displayed unsaved buffer text rather than disk to production_position", function()
    local a, win_a = two_windows("j2-show")
    local buf = vim.api.nvim_win_get_buf(win_a)
    -- Unsaved: the rule moved from line 2 (on disk) to line 3 (in the buffer).
    vim.api.nvim_buf_set_lines(buf, 1, 1, false, { ";; unsaved shift" })
    assert.is_true(vim.bo[buf].modified)
    local seen_source, seen_production
    with_restore(conjure, "production_position", function(source, production, cb)
      seen_source, seen_production = source, production
      cb({ line = 3, column = 1 }, nil, nil)
    end, function()
      with_restore(
        vim,
        "notify",
        function() end,
        function() jump.show({ path = a, line = 2 }, { name = "a/rule-a", ns = "a" }) end
      )
    end)
    assert.are.same("a/rule-a", seen_production)
    assert.truthy(seen_source:find(";; unsaved shift", 1, true))
    assert.are.same(win_a, vim.api.nvim_get_current_win())
    assert.are.same(buf, vim.api.nvim_get_current_buf())
    assert.are.same({ 3, 0 }, vim.api.nvim_win_get_cursor(0))
    vim.api.nvim_set_option_value("modified", false, { buf = buf })
    vim.cmd("only")
  end)

  it("end-to-end through real bb --production-position on unsaved multibyte text and miss", function()
    if vim.fn.executable("bb") ~= 1 then
      pending("bb not on PATH")
      return
    end
    local a, win_a = two_windows("j-bb-e2e")
    local win_b = vim.api.nvim_get_current_win()
    local buf_a = vim.api.nvim_win_get_buf(win_a)
    local nested_line = '  (let [s "日本語 😀 e\204\129"] (r/defrule rule-a [A] => 1))'
    vim.api.nvim_buf_set_lines(buf_a, 0, -1, false, {
      "(ns a)",
      ";; (r/defrule rule-a [CommentedOut] => 0)",
      nested_line,
    })
    assert.is_true(vim.bo[buf_a].modified)

    -- 1. Missing production leaves origin window, cursor, and jump history untouched.
    vim.api.nvim_win_set_cursor(0, { 1, 2 })
    local notified, pushed = nil, false
    with_restore(jump, "push_jump", function() pushed = true end, function()
      with_restore(vim, "notify", function(msg) notified = msg end, function()
        jump.show({ path = a }, { name = "a/no-such-rule", ns = "a" }, { transport = "bb" })
        vim.wait(10000, function() return notified ~= nil end, 25)
      end)
    end)
    assert.is_not_nil(notified, "bb production-position timed out on miss")
    assert.truthy(notified:find("not found", 1, true))
    assert.is_false(pushed)
    assert.are.same(win_b, vim.api.nvim_get_current_win())
    assert.are.same({ 1, 2 }, vim.api.nvim_win_get_cursor(0))

    -- 2. Nested production in unsaved buffer lands on exact opening `(` after multibyte text.
    local expected_byte_col = nested_line:find("(r/defrule", 1, true) - 1
    with_restore(vim, "notify", function() end, function()
      jump.show({ path = a }, { name = "a/rule-a", ns = "a" }, { transport = "bb" })
      vim.wait(10000, function() return vim.api.nvim_get_current_win() == win_a end, 25)
    end)
    assert.are.same(win_a, vim.api.nvim_get_current_win())
    assert.are.same({ 3, expected_byte_col }, vim.api.nvim_win_get_cursor(0))
    vim.api.nvim_set_option_value("modified", false, { buf = buf_a })
    vim.cmd("only")
  end)

  it("uses pre-resolved line/column from locate_production for unvisited files without a second call", function()
    local dir = scratch("j-preresolved")
    local file = write_file(dir .. "/a.clj", { "(ns a)", "  (r/defrule rule-a [A] => 1)" })
    vim.cmd("only")
    with_restore(conjure, "production_position", function() error("must not call production_position") end, function()
      with_restore(
        vim,
        "notify",
        function() end,
        function() jump.show({ path = file, line = 2, column = 3 }, { name = "a/rule-a", ns = "a" }) end
      )
    end)
    assert.are.same({ 2, 2 }, vim.api.nvim_win_get_cursor(0))
    vim.cmd("only")
  end)

  it("reports a pre-resolved position_error without opening the file or pushing a jump", function()
    local dir = scratch("j-preresolved-miss")
    local file = write_file(dir .. "/a.clj", { "(ns a)" })
    local b = write_file(dir .. "/b.clj", { "(ns b)" })
    vim.cmd("only")
    vim.cmd.edit(b)
    local origin = vim.api.nvim_get_current_win()
    local notified, pushed = nil, false
    with_restore(conjure, "production_position", function() error("must not call production_position") end, function()
      with_restore(jump, "push_jump", function() pushed = true end, function()
        with_restore(
          vim,
          "notify",
          function(msg) notified = msg end,
          function() jump.show({ path = file, position_error = "not-found" }, { name = "a/missing", ns = "a" }) end
        )
      end)
    end)
    assert.is_false(pushed)
    assert.are.same(origin, vim.api.nvim_get_current_win())
    assert.are.same(-1, vim.fn.bufnr(file))
    assert.truthy(notified:find("not found", 1, true))
    vim.cmd("only")
  end)

  it("opens a jar: URL through the zipfile form", function()
    local edited
    with_position({ line = 1, column = 1 }, nil, nil, function()
      with_restore(vim.g, "loaded_zipPlugin", "v32", function()
        with_restore(
          vim.cmd,
          "edit",
          function(path) edited = path end,
          function() jump.show({ path = "jar:file:/repo/lib.jar!/my/ns.clj" }, { name = "my.ns/my-rule", ns = "my.ns" }) end
        )
      end)
    end)
    assert.are.same("zipfile:///repo/lib.jar::my/ns.clj", edited)
  end)

  it("uses the older zipfile syntax when the plugin is below the boundary", function()
    local edited
    with_position({ line = 1, column = 1 }, nil, nil, function()
      with_restore(vim.g, "loaded_zipPlugin", "v30", function()
        with_restore(
          vim.cmd,
          "edit",
          function(path) edited = path end,
          function() jump.show({ path = "jar:file:/repo/lib.jar!/my/ns.clj" }, { name = "my.ns/my-rule", ns = "my.ns" }) end
        )
      end)
    end)
    assert.are.same("zipfile:/repo/lib.jar::my/ns.clj", edited)
  end)

  it("refuses a malformed jar URL before any side effect", function()
    local edited, notified
    with_restore(vim.cmd, "edit", function(path) edited = path end, function()
      with_restore(
        vim,
        "notify",
        function(msg) notified = msg end,
        function() jump.show({ path = "jar:file:/repo/lib.jar" }, { name = "my.ns/my-rule", ns = "my.ns" }) end
      )
    end)
    assert.is_nil(edited)
    assert.truthy(notified:find("cannot open", 1, true))
  end)

  it("strips the file: scheme for :edit", function()
    local dir = scratch("file-scheme")
    local a = write_file(dir .. "/a.clj", { "(ns a)", "(r/defrule rule-a [A] => 1)" })
    local nargs, edited
    with_position({ line = 2, column = 1 }, nil, nil, function()
      with_restore(vim.cmd, "edit", function(...)
        nargs = select("#", ...)
        edited = ...
      end, function() jump.show({ path = "file:" .. a }, { name = "a/rule-a", ns = "a" }) end)
    end)
    assert.are.same(1, nargs)
    assert.are.same(a, edited)
  end)
end)
