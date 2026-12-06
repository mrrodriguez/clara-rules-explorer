--- Locate a production's source, then show it.
--
-- A jump is two steps, in this order, because a failed jump must leave every
-- window, the jump list, and point exactly as they were:
--
--   1. *locate* — find a file without displaying or selecting anything: the
--      loaded var's `:file`/`:line` from the REPL (which reaches a namespace
--      loaded from a checkout that is not on the classpath), then an open
--      buffer whose own `ns` form names the namespace, then the source roots.
--   2. *show* — ask the shared Clojure `production-position` operation for the
--      production's opening form in the authoritative buffer/file text; only
--      when found, push the jump list, choose the window (one already showing
--      the file, else the previous window when jumping from the provenance
--      split, else the current window), open the file, and land on the opening
--      `(` at its code-point column.
--
-- Navigate's var-backed targets keep Conjure's `def-str` (the picker runs from
-- the source buffer, where Conjure can resolve its client); the provenance view
-- routes every visit through locate, so a production from another repo is
-- reachable whether or not its namespace is loaded.

local M = {}

local conjure = require("clara-explorer.conjure")
local edn = require("clara-explorer.edn")

local function def_str_module()
  local ok, action = pcall(require, "conjure.client.clojure.nrepl.action")
  if ok and action and action["def-str"] then return action end
  return nil
end

--- Push the current position onto the jump list.
function M.push_jump()
  pcall(vim.cmd, "normal! m'")
  local ok, win = pcall(vim.api.nvim_get_current_win)
  if ok then
    pcall(vim.fn.settagstack, win, {
      items = { { tagname = "clara-explorer", from = vim.fn.getpos(".") } },
    }, "a")
  end
end

--- Convert a `jar:file:/…!/entry` resource URL to Neovim's `zipfile://…::entry`
-- form (mirrors Conjure's own jar-path handling in
-- `conjure.client.clojure.nrepl.action`).
local function zipfile_url(url)
  local zip, entry = url:match("^jar:file:(.+)!/(.+)$")
  if not zip or not entry then return nil end
  local ver = tonumber((vim.g.loaded_zipPlugin or "v0"):sub(2)) or 0
  if ver > 31 then return "zipfile://" .. zip .. "::" .. entry end
  return "zipfile:" .. zip .. "::" .. entry
end

--- The filesystem path a location names, or nil for a jar URL, a REPL buffer
-- name, or anything else that is not a readable file.
local function file_path(path)
  if type(path) ~= "string" or path == "" or path:sub(1, 1) == "*" then return nil end
  local abs = path:match("^file:(.+)$") or path
  if abs:match("^/") or abs:match("^%a:[/\\]") then return abs end
  return nil
end

--- Read up to `count` lines of PATH without opening a buffer.
local function read_head(path, count)
  local ok, lines = pcall(vim.fn.readfile, path, "", count)
  if not ok or type(lines) ~= "table" then return nil end
  return lines
end

--- Open a located source in the current window: an absolute path, a `file:`
-- URL, or a `jar:` URL (through Neovim's zipfile support).  A file that already
-- has a loaded buffer is shown as that buffer rather than re-edited: `:edit` of
-- a modified buffer's own file fails with E37, and its unsaved text is what
-- `production-position` reads.
local function open_source(path)
  if not path or path == "" or path == "nil" then return false end
  local file = file_path(path)
  local existing = file and vim.fn.bufnr(file) or -1
  if existing ~= -1 and vim.api.nvim_buf_is_loaded(existing) then
    vim.api.nvim_win_set_buf(0, existing)
    return true
  end
  if path:match("^file:") then
    vim.cmd.edit((path:gsub("^file:", "")))
    return true
  end
  local zip = zipfile_url(path)
  if zip then
    vim.cmd.edit(zip)
    return true
  end
  if path:match("^/") or path:match("^%a:[/\\]") then
    vim.cmd.edit(path)
    return true
  end
  return false
end

--- The window to show a located file in: one already showing it, else — when
-- KEEP_WINDOW asks to preserve the current split (the provenance view) — the
-- previous window, else the current window.
local function navigation_window(path, keep_window)
  local file = file_path(path)
  if file then
    local buf = vim.fn.bufnr(file)
    if buf ~= -1 then
      local win = vim.fn.bufwinid(buf)
      if win ~= -1 then return win end
    end
  end
  if keep_window then
    local ok, nr = pcall(vim.fn.winnr, "#")
    if ok and nr and nr > 0 then return vim.fn.win_getid(nr) end
  end
  return vim.api.nvim_get_current_win()
end

-- ---------------------------------------------------------------------------
-- Namespace names

--- Skip the Clojure form starting at byte `i`; returns the byte after it.
-- Inside a collection, string literals, character literals, and `;` comments are
-- skipped whole, so a paren in any of them does not close the form early.
local function skip_form(text, i)
  local c = text:sub(i, i)
  local closer = ({ ["("] = ")", ["["] = "]", ["{"] = "}" })[c]
  if closer then
    local depth = 0
    local n = #text
    while i <= n do
      local ch = text:sub(i, i)
      if ch == '"' then
        i = skip_form(text, i) -- a string, via the branch below
        if not i then return nil end
      elseif ch == "\\" then
        i = i + 2 -- a character literal such as `\)`
      elseif ch == ";" then
        local nl = text:find("\n", i, true)
        i = nl and (nl + 1) or (n + 1)
      elseif ch == c then
        depth = depth + 1
        i = i + 1
      elseif ch == closer then
        depth = depth - 1
        i = i + 1
        if depth == 0 then return i end
      else
        i = i + 1
      end
    end
    return nil
  end
  if c == '"' then
    local j = i + 1
    while true do
      local ch = text:sub(j, j)
      if ch == "" then return nil end
      if ch == "\\" then
        j = j + 2
      elseif ch == '"' then
        return j + 1
      else
        j = j + 1
      end
    end
  end
  local _, e = text:find('^[^%s%[%]{}()",;]+', i)
  return e and e + 1 or nil
end

--- True when the byte at `s` is the first non-blank of its line.
local function at_line_start(text, s)
  local j = s - 1
  while j >= 1 do
    local ch = text:sub(j, j)
    if ch ~= " " and ch ~= "\t" then return ch == "\n" end
    j = j - 1
  end
  return true
end

--- The byte offset of the last character of the head of the `(ns …)` /
-- `(clojure.core/ns …)` form opened at byte `s`, or nil.  The head must end at a
-- delimiter, so `(nsx …)` and `(ns-helper …)` are not `ns` forms.
local function ns_head_end(text, s)
  for _, head in ipairs({ "ns", "clojure.core/ns" }) do
    local head_end = s + #head
    if text:sub(s + 1, head_end) == head then
      local after = text:sub(head_end + 1, head_end + 1)
      if after == "" or after:find('[%s()%[%]{}",;]') then return head_end end
    end
  end
  return nil
end

--- The `(ns …)` / `(clojure.core/ns …)` form starting at top level in TEXT:
-- returns its `(` offset and its head's last-byte offset, or nil.
-- One pass tracks collection depth, string literals, character literals, and
-- `;` comments, so a form nested in another form or inside any of those is not
-- a candidate — the shapes Emacs's `syntax-ppss` guard rejects.  Like Emacs, the
-- `(` must open its line (indentation aside): a top-level `ns` form does.
local function top_level_ns_form(text)
  local depth, i, n = 0, 1, #text
  while i <= n do
    local ch = text:sub(i, i)
    if ch == '"' then
      i = skip_form(text, i) or (n + 1)
    elseif ch == "\\" then
      i = i + 2 -- a character literal such as `\)`
    elseif ch == ";" then
      local nl = text:find("\n", i, true)
      i = nl and (nl + 1) or (n + 1)
    elseif ch == "(" or ch == "[" or ch == "{" then
      if depth == 0 and ch == "(" and at_line_start(text, i) then
        local head_end = ns_head_end(text, i)
        if head_end then return i, head_end end
      end
      depth = depth + 1
      i = i + 1
    elseif ch == ")" or ch == "]" or ch == "}" then
      if depth > 0 then depth = depth - 1 end
      i = i + 1
    else
      i = i + 1
    end
  end
  return nil
end

--- The namespace named by a Clojure source's `ns` form, or nil.
-- Reads text only, so a rejected candidate leaves nothing behind.  The form is
-- `(ns ^meta name …)` or `(clojure.core/ns ^meta name …)`; metadata is skipped
-- form-by-form, so `^:kw`, `^{:doc …}` and stacked metadata all work.  Strings,
-- character literals, and `;` comments are skipped whole, so a `;` inside a
-- docstring cannot truncate the scan.
function M.ns_name_from_text(text)
  if type(text) ~= "string" then return nil end
  local _, head_end = top_level_ns_form(text)
  if not head_end then return nil end
  local i = head_end + 1
  while true do
    i = text:find("%S", i)
    if not i then return nil end
    if text:sub(i, i) == "^" then
      i = skip_form(text, i + 1) -- the metadata form; the name follows
      if not i then return nil end
    else
      return text:match("^[%w%._%-%*/+!?<>=:]+", i)
    end
  end
end

--- The namespace of the source file at PATH, or nil.
function M.ns_name_of_file(path)
  local lines = read_head(path, 200)
  if not lines then return nil end
  return M.ns_name_from_text(table.concat(lines, "\n"))
end

--- NS's source path relative to a source directory, without an extension.
-- Dots become separators and dashes underscores, as Clojure munges a namespace
-- into a resource name.
function M.ns_relative_path(ns) return (ns:gsub("%.", "/"):gsub("%-", "_")) end

local function is_clojure_source(name) return name:match("%.clj[cs]?$") ~= nil end

--- The source-root walk's default skip list: compile output and vendor trees.
local DEFAULT_SKIP_DIRECTORIES = { "node_modules", "target", "out" }

--- Directory names the source-root walk never enters.  A configured list
-- replaces the defaults, so a project can add its own build directory; an empty
-- list skips nothing (dot-directories aside), as in Emacs.
local function skip_directories()
  local configured = vim.g.clara_explorer_source_roots_skip_directories
  if type(configured) == "table" then return configured end
  return DEFAULT_SKIP_DIRECTORIES
end

--- True when STR ends in SUFFIX.
local function ends_with(str, suffix) return #str >= #suffix and str:sub(-#suffix) == suffix end

--- Number of `/` separators in PATH: its depth, for shallowest-first order.
local function path_depth(path) return select(2, path:gsub("/", "")) end

--- Files at any depth under ROOT whose path ends in `/<relative>.clj` or
-- `/<relative>.cljc`, shallowest first, then by path, so the order never depends
-- on the filesystem's listing order.  Dot-directories and the SKIPPED names are
-- not entered: a compiled `.cljc` copy shares its source's `ns` form, so the
-- `ns` check alone cannot reject it.  `vim.fs.dir` follows no symlinked
-- directory (matching Emacs's `directory-files-recursively`) and skips an
-- unreadable one.
local function root_candidates(root, relative, skipped)
  local clj = "/" .. relative .. ".clj"
  local cljc = "/" .. relative .. ".cljc"
  local found = {}
  local iter = vim.fs.dir(root, {
    depth = math.huge,
    skip = function(dir)
      local name = vim.fs.basename(dir)
      return name:sub(1, 1) ~= "." and not skipped[name]
    end,
  })
  for name, kind in iter do
    if kind == "file" then
      local path = root .. "/" .. name
      if ends_with(path, clj) or ends_with(path, cljc) then found[#found + 1] = path end
    end
  end
  table.sort(found, function(a, b)
    local depth_a, depth_b = path_depth(a), path_depth(b)
    if depth_a ~= depth_b then return depth_a < depth_b end
    return a < b
  end)
  return found
end

--- Files under ROOTS that could hold NS: roots in order, shallowest first in
-- each.  The walk has no depth limit, so a root may be one checkout or a
-- directory of them, and a ruleset nested a few directories into a repo is
-- still found.
function M.source_root_candidates(ns, roots)
  local relative = M.ns_relative_path(ns)
  local skipped = {}
  for _, name in ipairs(skip_directories()) do
    skipped[name] = true
  end
  local out = {}
  for _, root in ipairs(roots or {}) do
    local normalized = vim.fs.normalize(root):gsub("/+$", "")
    if vim.fn.isdirectory(normalized) == 1 then vim.list_extend(out, root_candidates(normalized, relative, skipped)) end
  end
  return out
end

--- The directories `g:clara_explorer_source_roots` names, resolving its default.
-- The default is the parent of the REPL's project directory (a directory of
-- sibling checkouts); a configured list replaces it.
function M.source_roots(project_dir)
  local configured = vim.g.clara_explorer_source_roots
  if type(configured) == "table" and #configured > 0 then return configured end
  if type(project_dir) == "string" and project_dir ~= "" then
    return { vim.fs.dirname(vim.fs.normalize(project_dir)) }
  end
  return {}
end

--- Cached answer for the REPL's project directory.  It is a property of the
-- JVM, so it is asked once per Neovim session; `M.clear_caches` (called by
-- `:ClaraExplorerRefresh`) drops it after a reconnect.
M.project_dir_cache = nil

--- Clear the cached REPL project directory.
function M.clear_caches() M.project_dir_cache = nil end

local PROJECT_MARKERS = { "deps.edn", "project.clj", "bb.edn", ".git" }

--- The project root of BUFNR, from its own file path, or nil.
-- Uses the buffer's filesystem path (`file_path` of its name), not the buffer
-- number or raw name: `vim.fs.root` answers the process cwd both for a buffer
-- whose `buftype` is non-empty and for a URI buffer name (`clara-explorer://…`,
-- `zipfile:…`, `term://…`), which would silently search the wrong tree.
local function project_root_of_buffer(bufnr)
  if not (bufnr and vim.api.nvim_buf_is_valid(bufnr)) then return nil end
  local path = file_path(vim.api.nvim_buf_get_name(bufnr))
  if not path then return nil end
  return vim.fs.root(path, PROJECT_MARKERS)
end

--- The REPL's project directory, for the default source root.
-- Asks the REPL itself (`user.dir`, the JVM's working directory, matching
-- Emacs's `nrepl-project-dir`) through ORIGIN_BUFNR, and falls back to the
-- origin buffer's project root when there is no usable REPL.  The cached REPL
-- answer counts only while a session is connected, so disconnecting never pins
-- offline jumps in another repo to the old REPL's tree.  Calls `cb(dir)` with
-- the directory or nil.
function M.project_dir(origin_bufnr, eval_edn, cb)
  if M.project_dir_cache and conjure.connected() then
    cb(M.project_dir_cache)
    return
  end
  local function fallback() cb(project_root_of_buffer(origin_bufnr)) end
  eval_edn({
    code = '(System/getProperty "user.dir")',
    origin_bufnr = origin_bufnr,
    on_value = function(value)
      local ok, dir = pcall(edn.decode, value)
      if ok and type(dir) == "string" and dir ~= "" then
        M.project_dir_cache = dir
        cb(dir)
      else
        fallback()
      end
    end,
    on_error = fallback,
  })
end

-- ---------------------------------------------------------------------------
-- Locate

--- Source-location eval form: where the REPL places a production, as EDN
-- `{:file … :line …}`.  The loaded var's metadata comes first — it carries the
-- absolute file and line even when the namespace was loaded from a checkout
-- that is not on the classpath, where no resource exists — then the munged
-- `.clj` / `.cljc` classpath resource, with no line.  Two `%s` slots: the
-- fully-qualified name and the namespace, both as EDN strings.
local SOURCE_LOC_FORM = [[(do (require 'clojure.string 'clojure.java.io)
     (let [name (symbol %s)
           path (str (clojure.string/replace (munge %s) "." "/"))
           m (try (meta (resolve name)) (catch Throwable _ nil))
           as-url (fn [f]
                    (cond
                      (nil? f) nil
                      (clojure.string/starts-with? f "/") (str "file:" f)
                      (re-find #"^[a-zA-Z][a-zA-Z0-9+.-]*:" f) f
                      :else (some-> (clojure.java.io/resource f) str)))]
       (or (when-let [u (as-url (:file m))]
             {:file u :line (:line m)})
           (when-let [u (some-> (clojure.java.io/resource (str path ".clj")) str)]
             {:file u})
           (when-let [u (some-> (clojure.java.io/resource (str path ".cljc")) str)]
             {:file u}))))]]

--- The source-location form for NAME in NS.
function M.source_loc_code(ns, name) return SOURCE_LOC_FORM:format(conjure.edn_string(name), conjure.edn_string(ns)) end

--- The REPL eval `locate` and `project_dir` use unless a test injects one.
-- Conjure's `eval-str` never calls back without a connection (it only logs
-- `; No connection`), so asking it then would leave the jump waiting forever
-- instead of falling through to open buffers and the source roots.
local function repl_eval(opts)
  if not conjure.connected() then
    opts.on_error("clara-explorer: not connected to a Conjure REPL")
    return
  end
  conjure.eval_edn(opts)
end

--- The open buffer whose own `ns` form names NS, as a path, or nil.
-- Buffer-local evidence only: the connection's current namespace must not decide
-- this, or every buffer would answer NS while the REPL sits in it.
local function open_buffer_for_ns(ns)
  for _, buf in ipairs(vim.api.nvim_list_bufs()) do
    local name = vim.api.nvim_buf_get_name(buf)
    if vim.api.nvim_buf_is_loaded(buf) and is_clojure_source(name) then
      local lines = vim.api.nvim_buf_get_lines(buf, 0, 200, false)
      if M.ns_name_from_text(table.concat(lines, "\n")) == ns then return name end
    end
  end
  return nil
end

--- A source-root candidate whose `ns` form names NS, or nil.
local function source_root_file(ns, roots)
  for _, path in ipairs(M.source_root_candidates(ns, roots)) do
    if M.ns_name_of_file(path) == ns then return path end
  end
  return nil
end

--- Locate production TARGET without displaying or selecting anything.
-- Calls `cb(location)` with `{path = …}` or `{path = …, line = …}`, or
-- `cb(nil, reason)` when nothing found it.  `opts` carries `origin_bufnr` (the
-- buffer whose REPL answers and whose project supplies the default source
-- root) and an optional `eval_edn` for tests.  `origin_bufnr` defaults to the
-- current buffer: navigate's picker runs from the source buffer, which is the
-- one the jump started in.
--
-- Order: the REPL's var metadata and resource (step 1), an already-open buffer
-- whose `ns` form names the namespace (step 2), then the source roots (step 3).
-- `show` positions point using the shared `production-position` operation
-- against the displayed/unsaved buffer text.  Without a Conjure connection the
-- REPL step is skipped (see `repl_eval`), and a REPL error is named in the
-- final reason.
function M.locate(target, opts, cb)
  opts = opts or {}
  local eval_edn = opts.eval_edn or repl_eval
  local origin_bufnr = opts.origin_bufnr or vim.api.nvim_get_current_buf()
  local ns = target and target.ns
  local name = target and target.name
  cb = cb or function() end
  if not ns or not name then
    cb(nil, "clara-explorer: cannot resolve source for target")
    return
  end
  local function fall_through(repl_error)
    local open = open_buffer_for_ns(ns)
    if open then
      cb({ path = open })
      return
    end
    M.project_dir(origin_bufnr, eval_edn, function(project)
      local found = source_root_file(ns, M.source_roots(project))
      if found then
        cb({ path = found })
        return
      end
      cb(
        nil,
        ("clara-explorer: cannot locate %s%s — load it, open its source, or set g:clara_explorer_source_roots"):format(
          ns,
          type(repl_error) == "string" and (" (" .. repl_error .. ")") or ""
        )
      )
    end)
  end

  eval_edn({
    code = M.source_loc_code(ns, name),
    origin_bufnr = origin_bufnr,
    on_value = function(value)
      local ok, decoded = pcall(edn.decode, value)
      local file = ok and type(decoded) == "table" and decoded.file or nil
      if type(file) ~= "string" or file == "" or file:sub(1, 1) == "*" then
        fall_through()
        return
      end
      -- The line is checked by `show`, against the buffer it displays.
      cb({ path = file, line = type(decoded.line) == "number" and decoded.line or nil })
    end,
    on_error = function(message) fall_through(message) end,
  })
end

--- True when SHOW could display PATH: a loaded buffer already visits it, it is
-- an existing readable file, or it is a jar URL in Neovim's zipfile form.  Being
-- *located* is not the same as being displayable — the REPL can name a relative
-- path, an unreadable file, a directory, or a `jar:` URL Neovim cannot open —
-- and a jump must not move a window or push the jump list for a path it cannot
-- show.
local function openable(path)
  if type(path) ~= "string" or path == "" then return false end
  local file = file_path(path)
  if file then
    local buf = vim.fn.bufnr(file)
    if buf ~= -1 and vim.api.nvim_buf_is_loaded(buf) then return true end
    return vim.fn.filereadable(file) == 1
  end
  return zipfile_url(path) ~= nil
end

--- Authoritative source text for PATH without changing windows or pushing jumps.
-- An open loaded buffer's text (including unsaved edits) wins over the file on
-- disk. For a jar URL, reads an already-loaded buffer or temporarily loads the
-- zipfile entry when the archive exists on disk; returns nil only when a
-- filesystem path cannot be read.
local function source_text_for_path(path)
  local file = file_path(path)
  if file then
    local existing = vim.fn.bufnr(file)
    if existing ~= -1 and vim.api.nvim_buf_is_loaded(existing) then
      return table.concat(vim.api.nvim_buf_get_lines(existing, 0, -1, false), "\n")
    end
    local ok, lines = pcall(vim.fn.readfile, file)
    if ok and type(lines) == "table" then return table.concat(lines, "\n") end
    return nil
  end
  local zip = zipfile_url(path)
  if zip then
    local existing = vim.fn.bufnr(zip)
    if existing ~= -1 and vim.api.nvim_buf_is_loaded(existing) then
      return table.concat(vim.api.nvim_buf_get_lines(existing, 0, -1, false), "\n")
    end
    local jar_file = path:match("^jar:file:(.+)!/")
    if jar_file and vim.fn.filereadable(jar_file) == 1 then
      local buf = vim.fn.bufadd(zip)
      pcall(vim.fn.bufload, buf)
      local text = ""
      if vim.api.nvim_buf_is_loaded(buf) then
        text = table.concat(vim.api.nvim_buf_get_lines(buf, 0, -1, false), "\n")
      end
      pcall(vim.api.nvim_buf_delete, buf, { force = true })
      return text
    end
    return ""
  end
  return nil
end

--- Show a located source at TARGET's opening production form.
-- Resolves the position through the shared Clojure `production-position`
-- operation against the authoritative buffer/file text BEFORE pushing the jump
-- list or changing windows, so a missing production or unreadable source leaves
-- every window, point, and jump history untouched. `opts.keep_window` preserves
-- the current split (the provenance view) by preferring the previous window
-- when no window already shows PATH; ordinary navigate jumps stay in the
-- current window instead of clobbering a neighbor split.
function M.show(location, target, opts)
  opts = opts or {}
  local path = location and location.path
  if not openable(path) then
    vim.notify("clara-explorer: cannot open " .. tostring(path), vim.log.levels.WARN)
    return
  end
  local production = target and target.name
  if type(production) ~= "string" or production == "" then
    vim.notify("clara-explorer: missing production name", vim.log.levels.WARN)
    return
  end
  local source = source_text_for_path(path)
  if source == nil then
    vim.notify("clara-explorer: cannot open " .. tostring(path), vim.log.levels.WARN)
    return
  end
  local origin = vim.api.nvim_get_current_win()
  conjure.production_position(source, production, function(pos, err, err_code)
    if err or not pos then
      if err_code == "not-found" then
        vim.notify(
          ("clara-explorer: production %s not found in %s"):format(production, target.ns or path),
          vim.log.levels.WARN
        )
      else
        vim.notify(err or "clara-explorer: production-position failed", vim.log.levels.WARN)
      end
      return
    end
    if vim.api.nvim_win_is_valid(origin) then pcall(vim.api.nvim_set_current_win, origin) end
    M.push_jump()
    local win = navigation_window(path, opts.keep_window)
    if win and win ~= vim.api.nvim_get_current_win() then pcall(vim.api.nvim_set_current_win, win) end
    local opened, ok = pcall(open_source, path)
    if not ok or not opened then
      if vim.api.nvim_win_is_valid(origin) then pcall(vim.api.nvim_set_current_win, origin) end
      vim.notify("clara-explorer: cannot open " .. tostring(path), vim.log.levels.WARN)
      return
    end
    local line_count = vim.api.nvim_buf_line_count(0)
    local target_line = math.max(1, math.min(pos.line, line_count))
    local line_text = vim.api.nvim_buf_get_lines(0, target_line - 1, target_line, false)[1] or ""
    local byte_col = conjure.column_to_byte_col(line_text, pos.column) or 0
    pcall(vim.api.nvim_win_set_cursor, 0, { target_line, byte_col })
  end, {
    transport = opts.transport,
    origin_bufnr = opts.origin_bufnr,
  })
end

--- Jump to `target` (decoded table with `name`, `ns`, `source.var?`, …).
-- Var-backed targets reuse Conjure's `def-str` when it is loadable; everything
-- else locates first and shows only on success.
function M.jump(target, opts)
  opts = opts or {}
  local source = target.source or {}
  if source["var?"] then
    local action = def_str_module()
    if action then
      M.push_jump()
      action["def-str"]({ code = target.name, context = opts.caller_ns })
      return
    end
  end
  M.locate(target, opts, function(location, reason)
    if not location then
      vim.notify(reason or "clara-explorer: cannot locate production", vim.log.levels.WARN)
      return
    end
    M.show(location, target, {
      origin_bufnr = opts.origin_bufnr,
      transport = opts.transport,
    })
  end)
end

return M
