/*
 * Fukuii node configurator (docs/tools/configurator.md).
 *
 * The settings, their defaults and their documentation come from schema.json, which
 * scripts/docs/config-schema.sh generates from src/main/resources/conf/base/*.conf; this file adds only what the
 * shipped files do not say: the curated Essentials view, the examples, the keys that are read but unset by
 * default (EXTRA), and the checks that mirror the node's own start-up refusals.
 *
 * State is the network, the values that differ from the network's effective defaults (as HOCON literals), and the
 * launcher options. It lives in the URL fragment (shareable) and in localStorage.
 */
(function () {
  "use strict";

  const root = document.getElementById("fukuii-configurator");
  if (!root) return;

  // ---------------------------------------------------------------------------------------------------------------
  // Static knowledge
  // ---------------------------------------------------------------------------------------------------------------

  const NETWORKS = {
    etc: { label: "Ethereum Classic", family: "etc", chainId: "61", note: "ETC mainnet · proof of work (Ethash)" },
    mordor: { label: "Mordor", family: "etc", chainId: "63", note: "ETC testnet · proof of work" },
    gorgoroth: { label: "Gorgoroth", family: "etc", chainId: "63", note: "Private ETC test network (battlenet)" },
    eth: { label: "Ethereum", family: "eth", chainId: "1", note: "ETH mainnet · needs a consensus client" },
    sepolia: { label: "Sepolia", family: "eth", chainId: "11155111", note: "ETH testnet · needs a consensus client" },
    hoodi: { label: "Hoodi", family: "eth", chainId: "560048", note: "ETH testnet · needs a consensus client" },
    plataberget: {
      label: "Platåberget",
      family: "eth",
      chainId: "7091047534",
      note: "Public Glamsterdam testnet · needs a consensus client",
    },
    "hegota-devnet-0": {
      label: "hegota-devnet-0",
      family: "eth",
      chainId: "705632405",
      note: "Short-lived Hegotá devnet (ethPandaOps) · needs a consensus client",
    },
  };

  const SECTIONS = {
    "fukuii.conf": ["Node", "Data directory, node key, identity, shutdown."],
    "blockchains.conf": ["Chain selection", "Which chain the node runs."],
    "network.conf": ["Networking & APIs", "P2P server, discovery, peers, JSON-RPC, Engine API."],
    "sync.conf": ["Sync", "SNAP and regular sync, pivots, checkpoints, peer requests."],
    "db.conf": ["Database", "RocksDB location and memory."],
    "pruning.conf": ["Pruning", "How much state history the node keeps."],
    "history.conf": ["History expiry", "Which block bodies and receipts the node keeps."],
    "state.conf": ["State", "State storage, recovery and verification."],
    "state-read-caches.conf": ["State read caches", "Code and trie-node caches on the execution path."],
    "node-caching.conf": ["Node caching", "Trie node cache for basic pruning."],
    "inmemory-pruning-node-caching.conf": ["In-memory pruning cache", "Cache for pruning.mode = inmemory."],
    "txpool.conf": ["Transaction pool", "Pending transaction limits and timeouts."],
    "mining.conf": ["Mining", "Block production (ETC proof of work)."],
    "pow.conf": ["Ethash", "DAG location and mining threads."],
    "vm.conf": ["EVM", "Virtual machine and precompile backends."],
    "filter.conf": ["Filters", "eth_newFilter lifetimes."],
    "keystore.conf": ["Keystore", "Account key storage."],
    "tls.conf": ["TLS profiles", "Keystores and truststores the listeners refer to."],
    "metrics.conf": ["Metrics", "Prometheus endpoint and instrumentation."],
    "async.conf": ["Dispatchers", "Thread pools."],
    "tui.conf": ["Terminal UI", "The --tui dashboard and its alerts."],
    "logging.conf": ["Logging", "Log level, location and format."],
  };

  // Keys the node reads that conf/base leaves unset (they appear there only as comments).
  const EXTRA = [
    {
      key: "fukuii.network.rpc.apis",
      file: "network.conf",
      type: "apis",
      default: "null",
      doc:
        "Shared fallback for the JSON-RPC namespaces of HTTP, WebSocket and IPC (and the Engine API's eth_, net_ and " +
        "web3_ pass-through). Unset: HTTP and WebSocket serve eth, net, web3, fukuii; IPC adds personal, debug, admin, " +
        "miner, txpool and trace. The rpc namespace is always on.",
    },
    {
      key: "fukuii.network.rpc.http.apis",
      file: "network.conf",
      type: "apis",
      default: "null",
      doc: "JSON-RPC namespaces served over HTTP(S). Unset: rpc.apis, else eth, net, web3, fukuii.",
    },
    {
      key: "fukuii.network.rpc.ws.apis",
      file: "network.conf",
      type: "apis",
      default: "null",
      doc: "JSON-RPC namespaces served over WebSocket. Unset: rpc.apis, else eth, net, web3, fukuii.",
    },
    {
      key: "fukuii.network.rpc.ipc.apis",
      file: "network.conf",
      type: "apis",
      default: "null",
      doc:
        "JSON-RPC namespaces served over the IPC socket. Unset: rpc.apis, else eth, net, web3, fukuii, personal, " +
        "debug, admin, miner, txpool, trace (the socket is owner read/write only).",
    },
    {
      key: "fukuii.network.engine-api.jwt-secret-path",
      file: "network.conf",
      type: "string",
      default: "null",
      doc:
        "Path to the JWT secret the consensus client authenticates with (64 hex characters). Unset: " +
        "<datadir>/jwt.hex, created (0600) when missing. Give the consensus client the same file " +
        "(--execution-jwt). Use an absolute path to share the secret or keep it when the datadir moves.",
    },
    {
      key: "fukuii.sync.snap-sync.storage-scheme",
      file: "sync.conf",
      type: "string",
      default: '"hash"',
      doc:
        "How SNAP sync lays out the state trie: hash (one node per hash) or path (one node per trie path, which " +
        "allows inline pruning). The ETH-family presets set path. Changing it on an existing datadir needs a resync.",
    },
    {
      key: "fukuii.db.rocksdb.memory-budget",
      file: "db.conf",
      type: "number",
      default: "null",
      doc:
        "Total RocksDB cache budget in bytes (blocks + memtables). Set this one number to size RocksDB; " +
        "block-cache-size and db-write-buffer-size are then ignored. Off-heap: process RSS is about -Xmx + " +
        "MaxDirectMemorySize + ~0.3 GiB + this.",
    },
    {
      key: "fukuii.blockchains.custom-chains-dir",
      file: "blockchains.conf",
      type: "string",
      default: "null",
      doc:
        "A directory of <network>-chain.conf files. A custom chain overrides a built-in chain of the same name. " +
        "See the Custom Networks runbook.",
    },
    {
      key: "fukuii.network.discovery.use-bootstrap-nodes",
      file: "network.conf",
      type: "boolean",
      default: "true",
      doc:
        "Whether the chain's bootstrap nodes (and DNS seeding) are used at all. The enterprise launcher modifier " +
        "turns it off unless the config sets it.",
    },
    {
      key: "fukuii.secure-random-algo",
      file: "fukuii.conf",
      type: "string",
      default: "null",
      doc: 'A java.security.SecureRandom algorithm, e.g. "NativePRNG". Unset: the JVM default.',
    },
  ];

  const ALL_APIS = [
    ["eth", "Chain, state, transactions, subscriptions"],
    ["net", "net_version, net_listening, net_peerCount"],
    ["web3", "web3_clientVersion, web3_sha3"],
    ["fukuii", "Fukuii extensions"],
    ["txpool", "Pending transaction pool"],
    ["trace", "Transaction and block tracing"],
    ["debug", "Debug and tracing internals"],
    ["admin", "Peers, chain import/export, log level"],
    ["personal", "Key management (unlocks accounts)"],
    ["miner", "Start/stop mining, etherbase"],
    ["mcp", "Model Context Protocol tools"],
    ["qa", "QA tools (qa_mineBlocks)"],
    ["test", "Test-mode methods"],
    ["testing", "Testing methods"],
  ];
  const SENSITIVE_APIS = ["personal", "debug", "admin", "miner", "qa", "test", "testing"];
  const DEFAULT_APIS = { http: "eth,net,web3,fukuii", ws: "eth,net,web3,fukuii", ipc: "eth,net,web3,fukuii,personal,debug,admin,miner,txpool,trace" };

  const GiB = 1073741824;

  // ---------------------------------------------------------------------------------------------------------------
  // Examples. Values are HOCON literals; launcher options sit beside them.
  // ---------------------------------------------------------------------------------------------------------------

  const EXAMPLES = [
    {
      id: "mordor-quickstart",
      title: "Mordor quick start",
      tag: "ETC testnet",
      blurb: "The fastest way to see a node sync: Mordor, SNAP sync, the terminal dashboard and INFO logs.",
      network: "mordor",
      launcher: { tui: true },
      values: { "logging.logs-level": '"INFO"' },
    },
    {
      id: "etc-full",
      title: "ETC full node",
      tag: "ETC mainnet",
      blurb: "A home or server full node with the shipped defaults, local JSON-RPC and Prometheus metrics.",
      network: "etc",
      launcher: { heap: "4g" },
      values: { "fukuii.metrics.enabled": "true", "logging.logs-level": '"INFO"' },
    },
    {
      id: "etc-archive",
      title: "ETC archive / explorer",
      tag: "ETC mainnet",
      blurb:
        "Every historical state kept and executed from genesis, for explorers and analytics: archive pruning, " +
        "regular sync, tracing namespaces and WebSocket subscriptions. Needs several TB and days to sync.",
      network: "etc",
      launcher: { heap: "8g" },
      values: {
        "fukuii.pruning.mode": '"archive"',
        "fukuii.sync.do-snap-sync": "false",
        "fukuii.db.rocksdb.memory-budget": String(4 * GiB),
        "fukuii.network.rpc.http.apis": '"eth,net,web3,fukuii,debug,trace,txpool"',
        "fukuii.network.rpc.ws.enabled": "true",
        "fukuii.network.rpc.ws.apis": '"eth,net,web3,fukuii"',
        "fukuii.metrics.enabled": "true",
      },
    },
    {
      id: "etc-miner",
      title: "ETC solo miner",
      tag: "ETC mainnet",
      blurb:
        "Mine with the built-in Ethash miner or serve work to external miners (eth_getWork). Set your coinbase " +
        "before you start.",
      network: "etc",
      launcher: { heap: "4g" },
      values: {
        "fukuii.mining.mining-enabled": "true",
        "fukuii.mining.coinbase": '""',
        "fukuii.network.rpc.http.apis": '"eth,net,web3,fukuii,miner"',
        "fukuii.metrics.enabled": "true",
      },
    },
    {
      id: "sepolia-cl",
      title: "Sepolia + consensus client",
      tag: "ETH testnet",
      blurb:
        "An execution client for Sepolia paired with a consensus client (Lighthouse, Teku, Prysm, Nimbus, Lodestar) " +
        "over the Engine API on localhost:8551, sharing the JWT secret fukuii creates at <datadir>/jwt.hex.",
      network: "sepolia",
      launcher: { heap: "6g" },
      values: {
        "fukuii.metrics.enabled": "true",
        "logging.logs-level": '"INFO"',
      },
    },
    {
      id: "eth-mainnet",
      title: "Ethereum mainnet",
      tag: "ETH mainnet",
      blurb:
        "Sized for a 16 GiB host as conf/base/db.conf recommends: 8 GiB heap and a 2 GiB RocksDB budget. " +
        "Needs a consensus client on the Engine API.",
      network: "eth",
      launcher: { heap: "8g" },
      values: {
        "fukuii.db.rocksdb.memory-budget": String(2 * GiB),
        "fukuii.metrics.enabled": "true",
      },
    },
    {
      id: "public-rpc",
      title: "RPC behind a reverse proxy",
      tag: "Serving",
      blurb:
        "JSON-RPC on all interfaces for a TLS-terminating proxy on a private network, read-only namespaces, " +
        "WebSocket on, per-IP rate limit. Never publish the port itself to the internet.",
      network: "etc",
      launcher: { heap: "4g" },
      values: {
        "fukuii.network.rpc.http.interface": '"0.0.0.0"',
        "fukuii.network.rpc.http.allow-insecure-bind": "true",
        "fukuii.network.rpc.http.apis": '"eth,net,web3"',
        "fukuii.network.rpc.http.rate-limit.enabled": "true",
        "fukuii.network.rpc.http.rate-limit.min-request-interval": '"1.second"',
        "fukuii.network.rpc.ws.enabled": "true",
        "fukuii.network.rpc.ws.interface": '"0.0.0.0"',
        "fukuii.network.rpc.ws.allow-insecure-bind": "true",
        "fukuii.network.rpc.ws.apis": '"eth,net,web3"',
        "fukuii.network.rpc.graphql.enabled": "false",
      },
    },
    {
      id: "low-resource",
      title: "Low-resource host",
      tag: "Raspberry Pi · small VPS",
      blurb:
        "Fewer peers, a 512 MiB RocksDB budget and a 2 GiB heap, GraphQL off. Pair it with Mordor or a fast SSD; " +
        "ETC mainnet on an SD card will not keep up.",
      network: "mordor",
      launcher: { heap: "2g" },
      values: {
        "fukuii.network.peer.min-outgoing-peers": "8",
        "fukuii.network.peer.max-outgoing-peers": "15",
        "fukuii.network.peer.max-incoming-peers": "10",
        "fukuii.db.rocksdb.memory-budget": String(512 * 1048576),
        "fukuii.network.rpc.graphql.enabled": "false",
      },
    },
    {
      id: "consortium",
      title: "Private / consortium network",
      tag: "Permissioned",
      blurb:
        "No public discovery, no UPnP, bootstrap nodes off, and a node allowlist: only the enodes you list may " +
        "connect. Starts from Gorgoroth; point custom-chains-dir at your own chain for a real deployment.",
      network: "gorgoroth",
      launcher: {},
      values: {
        "fukuii.network.automatic-port-forwarding": "false",
        "fukuii.network.discovery.use-bootstrap-nodes": "false",
        "fukuii.network.peer.node-allowlist.enabled": "true",
        "fukuii.network.peer.node-allowlist.nodes": "[]",
      },
    },
  ];

  // ---------------------------------------------------------------------------------------------------------------
  // Schema and literals
  // ---------------------------------------------------------------------------------------------------------------

  let SETTINGS = []; // [{key, file, type, default, doc, env?, extra?}]
  let BY_KEY = {};
  let PRESETS = {};
  let HISTORY_POINTS = {}; // network -> named history-cutoffs of its chain file

  const isQuoted = (s) => s.length >= 2 && s[0] === '"' && s[s.length - 1] === '"';

  // A literal as it is compared and emitted: strings quoted, everything else as written.
  function norm(lit, type) {
    if (lit === undefined || lit === null) return "null";
    let s = String(lit).trim();
    if (s === "" || s === "null") return s === "" ? '""' : "null";
    if (type === "boolean" || type === "number" || type === "list" || type === "object") return s;
    if (isQuoted(s) || s.startsWith("${") || s.startsWith("[") || s.startsWith("{")) return s;
    if (/^-?\d+(\.\d+)?$/.test(s) && type !== "string" && type !== "duration" && type !== "size") return s;
    return JSON.stringify(s);
  }

  function text(lit) {
    if (lit === undefined || lit === null || lit === "null") return "";
    if (isQuoted(lit)) {
      try {
        return JSON.parse(lit);
      } catch (e) {
        return lit.slice(1, -1);
      }
    }
    return lit;
  }

  function preset(net) {
    return PRESETS[net] || {};
  }

  function defaultLit(key, net) {
    const s = BY_KEY[key];
    const p = preset(net || state.network)[key];
    if (p !== undefined) return norm(p, s ? s.type : "string");
    return s ? norm(s.default, s.type) : "null";
  }

  function get(key) {
    return key in state.values ? state.values[key] : defaultLit(key);
  }

  function getText(key) {
    return text(get(key));
  }

  function getBool(key) {
    return get(key) === "true";
  }

  function set(key, lit) {
    const s = BY_KEY[key];
    const n = norm(lit, s ? s.type : "string");
    if (n === defaultLit(key)) delete state.values[key];
    else state.values[key] = n;
    changed();
  }

  function reset(key) {
    delete state.values[key];
    changed();
  }

  // ---------------------------------------------------------------------------------------------------------------
  // State
  // ---------------------------------------------------------------------------------------------------------------

  const STORE = "fukuii-configurator/v1";
  let state = blankState("etc");

  function blankState(network) {
    return { network, example: null, values: {}, unknown: {}, launcher: { heap: "", tui: false, target: "bin" } };
  }

  function encodeState() {
    const compact = { n: state.network, e: state.example, v: state.values, u: state.unknown, l: state.launcher };
    const json = JSON.stringify(compact);
    return btoa(unescape(encodeURIComponent(json))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  }

  function decodeState(s) {
    try {
      const b64 = s.replace(/-/g, "+").replace(/_/g, "/");
      const c = JSON.parse(decodeURIComponent(escape(atob(b64))));
      if (!c || !NETWORKS[c.n]) return null;
      const st = blankState(c.n);
      st.example = c.e || null;
      st.values = c.v && typeof c.v === "object" ? c.v : {};
      st.unknown = c.u && typeof c.u === "object" ? c.u : {};
      st.launcher = Object.assign(st.launcher, c.l || {});
      return st;
    } catch (e) {
      return null;
    }
  }

  function persist() {
    const enc = encodeState();
    try {
      localStorage.setItem(STORE, enc);
    } catch (e) {
      /* private mode */
    }
    const url = location.pathname + location.search + "#c=" + enc;
    history.replaceState(null, "", url);
  }

  function restore() {
    const m = location.hash.match(/[#&]c=([A-Za-z0-9_-]+)/);
    if (m) {
      const st = decodeState(m[1]);
      if (st) return st;
    }
    try {
      const saved = localStorage.getItem(STORE);
      if (saved) return decodeState(saved);
    } catch (e) {
      /* private mode */
    }
    return null;
  }

  // ---------------------------------------------------------------------------------------------------------------
  // DOM helpers
  // ---------------------------------------------------------------------------------------------------------------

  function h(tag, attrs, ...children) {
    const el = document.createElement(tag);
    if (attrs)
      for (const [k, v] of Object.entries(attrs)) {
        if (v === undefined || v === null || v === false) continue;
        if (k === "class") el.className = v;
        else if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
        else if (k === "html") el.innerHTML = v;
        else el.setAttribute(k, v === true ? "" : v);
      }
    for (const c of children.flat()) {
      if (c === undefined || c === null || c === false) continue;
      el.append(c instanceof Node ? c : document.createTextNode(String(c)));
    }
    return el;
  }

  const controls = []; // {key, el, kind, row?}
  const visibility = []; // {el, show}

  function bind(key, el, kind) {
    controls.push({ key, el, kind });
    return el;
  }

  function syncControls() {
    for (const c of controls) {
      if (!c.el.isConnected) continue;
      if (document.activeElement === c.el) continue;
      const lit = get(c.key);
      if (c.kind === "toggle") c.el.checked = lit === "true";
      else if (c.kind === "apis") c.el._set(text(lit));
      else if (c.kind === "raw") c.el.value = lit === "null" ? "" : lit;
      else c.el.value = !(c.key in state.values) && lit.includes("${") ? "" : text(lit);
    }
    for (const v of visibility) v.el.hidden = !v.show();
    root.querySelectorAll("[data-key]").forEach((row) => {
      row.classList.toggle("fkc-changed", row.dataset.key in state.values);
    });
  }

  // A control for one key, by its type.
  function control(key, opts) {
    opts = opts || {};
    const s = BY_KEY[key];
    const type = opts.kind || (s ? s.type : "string");
    if (type === "boolean" || type === "toggle") {
      const input = h("input", {
        type: "checkbox",
        role: "switch",
        "aria-label": opts.label || key,
        onchange: (e) => set(key, e.target.checked ? "true" : "false"),
      });
      return h("label", { class: "fkc-switch" }, bind(key, input, "toggle"), h("span", { class: "fkc-slider" }));
    }
    if (type === "select") {
      const sel = h(
        "select",
        { "aria-label": opts.label || key, onchange: (e) => set(key, e.target.value === "" ? defaultLit(key) : JSON.stringify(e.target.value)) },
        opts.options.map(([v, l]) => h("option", { value: v }, l))
      );
      return bind(key, sel, "select");
    }
    if (type === "apis") return apiPicker(key, opts);
    if (type === "list" || type === "object") {
      const ta = h("textarea", {
        rows: 2,
        spellcheck: "false",
        "aria-label": opts.label || key,
        placeholder: s ? s.default : "[]",
        onchange: (e) => (e.target.value.trim() === "" ? reset(key) : set(key, e.target.value.trim())),
      });
      return bind(key, ta, "raw");
    }
    const isNum = type === "number";
    const input = h("input", {
      type: "text",
      inputmode: isNum ? "decimal" : undefined,
      spellcheck: "false",
      "aria-label": opts.label || key,
      placeholder: opts.placeholder || placeholderFor(key),
      oninput: (e) => {
        const v = e.target.value;
        if (v.trim() === "") return reset(key);
        if (isNum) {
          if (/^-?\d+(\.\d+)?$/.test(v.trim())) set(key, v.trim());
          e.target.classList.toggle("fkc-invalid", !/^-?\d+(\.\d+)?$/.test(v.trim()));
          return;
        }
        set(key, JSON.stringify(v));
      },
    });
    return bind(key, input, "text");
  }

  function placeholderFor(key) {
    const d = defaultLit(key);
    if (d === "null") return "unset";
    if (d.includes("${"))
      return d
        .replace(/\$\{user\.home\}/g, "~")
        .replace(/\$\{fukuii\.blockchains\.network\}/g, state.network)
        .replace(/\$\{fukuii\.datadir\}/g, "<datadir>")
        .replace(/\$\{fukuii\.([\w.-]+)\}/g, "<$1>")
        .replace(/"/g, "");
    return text(d);
  }

  function apiPicker(key, opts) {
    const transport = key.includes(".http.") ? "http" : key.includes(".ws.") ? "ws" : key.includes(".ipc.") ? "ipc" : "http";
    const wrap = h("div", { class: "fkc-apis", role: "group", "aria-label": opts.label || key });
    const boxes = {};
    for (const [name, desc] of ALL_APIS) {
      const cb = h("input", { type: "checkbox", value: name, onchange: () => commit() });
      boxes[name] = cb;
      wrap.append(
        h(
          "label",
          { class: "fkc-chip" + (SENSITIVE_APIS.includes(name) ? " fkc-chip-sensitive" : ""), title: desc },
          cb,
          h("span", null, name)
        )
      );
    }
    function commit() {
      const picked = ALL_APIS.map(([n]) => n).filter((n) => boxes[n].checked);
      const joined = picked.join(",");
      if (sameSet(joined, inheritedApis(transport))) reset(key);
      else set(key, JSON.stringify(joined));
    }
    wrap._set = () => {
      const on = new Set(apisFor(transport));
      for (const [n, cb] of Object.entries(boxes)) cb.checked = on.has(n);
    };
    return bind(key, wrap, "apis");
  }

  // A namespace value as the node reads it: a comma-separated string or a HOCON list, names not case sensitive.
  const splitApis = (s) =>
    String(s || "")
      .toLowerCase()
      .replace(/[\[\]"]/g, " ")
      .split(/[\s,]+/)
      .filter(Boolean);
  const sameSet = (a, b) => {
    const x = new Set(Array.isArray(a) ? a : splitApis(a)),
      y = new Set(Array.isArray(b) ? b : splitApis(b));
    return x.size === y.size && [...x].every((v) => y.has(v));
  };

  // What a transport inherits when its own key is unset: rpc.apis if that is set (even to ""), else its default.
  function inheritedApis(transport) {
    const shared = get("fukuii.network.rpc.apis");
    return shared === "null" ? splitApis(DEFAULT_APIS[transport]) : splitApis(text(shared));
  }

  function apisFor(transport) {
    const own = get(`fukuii.network.rpc.${transport}.apis`);
    return own === "null" ? inheritedApis(transport) : splitApis(text(own));
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Essentials view
  // ---------------------------------------------------------------------------------------------------------------

  const family = () => NETWORKS[state.network].family;
  const isEth = () => family() === "eth";
  const isEtc = () => family() === "etc";

  function field(key, label, help, opts) {
    opts = opts || {};
    const row = h(
      "div",
      { class: "fkc-field", "data-key": key },
      h(
        "div",
        { class: "fkc-field-text" },
        h("label", { class: "fkc-field-label" }, label),
        help ? h("div", { class: "fkc-field-help" }, help) : null,
        h("code", { class: "fkc-field-key", title: "Configuration key" }, key)
      ),
      h(
        "div",
        { class: "fkc-field-control" },
        control(key, Object.assign({ label }, opts)),
        h("button", { class: "fkc-reset", type: "button", title: "Back to the default", onclick: () => reset(key) }, "↺")
      )
    );
    if (opts.show) visibility.push({ el: row, show: opts.show });
    return row;
  }

  function group(title, intro, ...rows) {
    return h("section", { class: "fkc-group" }, h("h3", null, title), intro ? h("p", { class: "fkc-group-intro" }, intro) : null, rows);
  }

  function launcherField(label, help, input) {
    return h(
      "div",
      { class: "fkc-field fkc-field-launcher" },
      h("div", { class: "fkc-field-text" }, h("label", { class: "fkc-field-label" }, label), h("div", { class: "fkc-field-help" }, help), h("code", { class: "fkc-field-key" }, "start command")),
      h("div", { class: "fkc-field-control" }, input)
    );
  }

  function renderEssentials(container) {
    container.replaceChildren();

    const netSelect = h(
      "select",
      {
        "aria-label": "Network",
        onchange: (e) => switchNetwork(e.target.value),
      },
      h("optgroup", { label: "Ethereum Classic family" }, Object.entries(NETWORKS).filter(([, n]) => n.family === "etc").map(([id, n]) => h("option", { value: id }, `${n.label} — ${n.note}`))),
      h("optgroup", { label: "Ethereum family" }, Object.entries(NETWORKS).filter(([, n]) => n.family === "eth").map(([id, n]) => h("option", { value: id }, `${n.label} — ${n.note}`)))
    );
    netSelect.value = state.network;

    const heap = h("select", {
      "aria-label": "JVM heap",
      onchange: (e) => {
        state.launcher.heap = e.target.value;
        changed();
      },
    }, [["", "3 GiB (launcher default)"], ["2g", "2 GiB"], ["4g", "4 GiB"], ["6g", "6 GiB"], ["8g", "8 GiB"], ["12g", "12 GiB"], ["16g", "16 GiB"]].map(([v, l]) => h("option", { value: v }, l)));
    heap.value = state.launcher.heap || "";

    const tui = h("input", {
      type: "checkbox",
      role: "switch",
      "aria-label": "Terminal UI",
      onchange: (e) => {
        state.launcher.tui = e.target.checked;
        changed();
      },
    });
    tui.checked = !!state.launcher.tui;

    const budgetOptions = [["", "Unset (block cache 512 MiB + write buffers)"], [String(512 * 1048576), "512 MiB"], [String(GiB), "1 GiB"], [String(2 * GiB), "2 GiB"], [String(4 * GiB), "4 GiB"], [String(8 * GiB), "8 GiB"]];
    const budget = h(
      "select",
      { "aria-label": "RocksDB memory budget", onchange: (e) => (e.target.value === "" ? reset("fukuii.db.rocksdb.memory-budget") : set("fukuii.db.rocksdb.memory-budget", e.target.value)) },
      budgetOptions.map(([v, l]) => h("option", { value: v }, l))
    );
    controls.push({ key: "fukuii.db.rocksdb.memory-budget", el: budget, kind: "raw" });
    const budgetRow = h(
      "div",
      { class: "fkc-field", "data-key": "fukuii.db.rocksdb.memory-budget" },
      h("div", { class: "fkc-field-text" }, h("label", { class: "fkc-field-label" }, "RocksDB memory budget"), h("div", { class: "fkc-field-help" }, "One number for the database's off-heap caches. Process memory is roughly heap + 0.8 GiB + this."), h("code", { class: "fkc-field-key" }, "fukuii.db.rocksdb.memory-budget")),
      h("div", { class: "fkc-field-control" }, budget, h("button", { class: "fkc-reset", type: "button", title: "Back to the default", onclick: () => reset("fukuii.db.rocksdb.memory-budget") }, "↺"))
    );

    const POINT_LABELS = { merge: "From the merge", prague: "From Prague", osaka: "From Osaka", spiral: "From Spiral" };
    const historyOptions = () => {
      const opts = [["none", isEtc() ? "Keep everything (recommended on ETC)" : "Keep everything"]];
      for (const p of HISTORY_POINTS[state.network] || []) opts.push([p, POINT_LABELS[p] || "From " + p]);
      opts.push(["pivot", "From the SNAP pivot"]);
      const cur = getText("fukuii.history.chain");
      if (cur && !opts.some(([v]) => v === cur)) opts.push([cur, cur + " (as imported)"]);
      return opts;
    };

    container.append(
      group(
        "Network",
        null,
        h(
          "div",
          { class: "fkc-field", "data-key": "fukuii.blockchains.network" },
          h("div", { class: "fkc-field-text" }, h("label", { class: "fkc-field-label" }, "Chain"), h("div", { class: "fkc-field-help" }, "Selects the preset the file includes. ETH-family chains need a consensus client on the Engine API."), h("code", { class: "fkc-field-key" }, 'include classpath("conf/<network>.conf")')),
          h("div", { class: "fkc-field-control" }, netSelect)
        ),
        field("fukuii.datadir", "Data directory", "Blockchain database, node key, logs. Put it on an SSD with room to grow. Docker images use /app/data."),
        field("fukuii.client-identity", "Client identity", "Appended to the client ID peers see in the Hello message.", { placeholder: "unset" })
      ),
      group(
        "Sync & storage",
        null,
        field("fukuii.sync.do-snap-sync", "SNAP sync", isEth() ? "ETH chains follow the consensus client; the presets turn SNAP off and sync blocks the CL sends." : "On: download recent state from peers, then import blocks (hours). Off: execute every block from genesis (days)."),
        field("fukuii.sync.snap-sync.storage-scheme", "Trie storage scheme", "hash or path. Changing it on an existing datadir needs a fresh sync.", { kind: "select", options: [["hash", "hash"], ["path", "path"]] }),
        field("fukuii.pruning.mode", "Pruning", "basic keeps recent state (default); archive keeps every historical state. Changing it needs a fresh database.", { kind: "select", options: [["basic", "basic — reference-counted"], ["archive", "archive — keep all state"], ["inmemory", "inmemory — in-memory reference counting"]] }),
        field("fukuii.history.chain", "History expiry", "Which block bodies and receipts to keep. A prune is one-way.", { kind: "select", options: historyOptions() }),
        budgetRow,
        launcherField("JVM heap", "Passed as -J-Xmx to the launcher. Leave room for RocksDB and the OS page cache.", heap)
      ),
      group(
        "Peers (P2P)",
        null,
        field("fukuii.network.server-address.port", "P2P port (TCP)", "Open it in your firewall for inbound peers."),
        field("fukuii.network.discovery.port", "Discovery port (UDP)", "Usually the same number as the P2P port."),
        field("fukuii.network.discovery.discovery-enabled", "Peer discovery", "Off for private networks: peers come from static nodes or the allowlist."),
        field("fukuii.network.automatic-port-forwarding", "UPnP port forwarding", "Asks your router to forward the P2P port."),
        field("fukuii.network.peer.min-outgoing-peers", "Minimum outgoing peers", null),
        field("fukuii.network.peer.max-outgoing-peers", "Maximum outgoing peers", null),
        field("fukuii.network.peer.max-incoming-peers", "Maximum incoming peers", "Keep at least the minimum outgoing count so the network stays connected."),
        field("fukuii.network.server-address.advertised-address", "Advertised address", "Public IP or host name in your enode, when auto-detection gets it wrong (CGNAT, port mapping).", { placeholder: "auto-detected" })
      ),
      group(
        "JSON-RPC",
        "HTTP serves eth, net, web3 and fukuii on localhost by default. Anything beyond localhost needs TLS or an explicit plaintext opt-in, or the node refuses to start.",
        field("fukuii.network.rpc.http.enabled", "HTTP endpoint", null),
        field("fukuii.network.rpc.http.interface", "HTTP interface", "localhost, an address, or 0.0.0.0 for all interfaces.", { show: () => getBool("fukuii.network.rpc.http.enabled") }),
        field("fukuii.network.rpc.http.port", "HTTP port", null, { show: () => getBool("fukuii.network.rpc.http.enabled") }),
        field("fukuii.network.rpc.http.apis", "HTTP namespaces", "Red ones are sensitive: keep them on loopback or behind client certificates.", { kind: "apis", show: () => getBool("fukuii.network.rpc.http.enabled") }),
        field("fukuii.network.rpc.http.allow-insecure-bind", "Allow plaintext off loopback", "Accept plaintext HTTP on a non-loopback interface (for a TLS-terminating proxy on a private network).", { show: () => getBool("fukuii.network.rpc.http.enabled") && !isLoopback(getText("fukuii.network.rpc.http.interface")) }),
        field("fukuii.network.rpc.ws.enabled", "WebSocket endpoint", "Needed for eth_subscribe."),
        field("fukuii.network.rpc.ws.interface", "WebSocket interface", null, { show: () => getBool("fukuii.network.rpc.ws.enabled") }),
        field("fukuii.network.rpc.ws.port", "WebSocket port", null, { show: () => getBool("fukuii.network.rpc.ws.enabled") }),
        field("fukuii.network.rpc.ws.apis", "WebSocket namespaces", null, { kind: "apis", show: () => getBool("fukuii.network.rpc.ws.enabled") }),
        field("fukuii.network.rpc.ws.allow-insecure-bind", "Allow plaintext WebSocket off loopback", null, { show: () => getBool("fukuii.network.rpc.ws.enabled") && !isLoopback(getText("fukuii.network.rpc.ws.interface")) }),
        field("fukuii.network.rpc.ipc.enabled", "IPC socket", "A Unix socket in the datadir, owner read/write only."),
        field("fukuii.network.rpc.graphql.enabled", "GraphQL", "POST /graphql on the HTTP port.")
      ),
      group(
        "Engine API",
        "How the consensus client drives an ETH-family execution client. Authenticated with a shared JWT secret.",
        field("fukuii.network.engine-api.enabled", "Engine API", "Required on ETH chains: without a consensus client the node does not follow the chain."),
        field("fukuii.network.engine-api.interface", "Interface", null, { show: () => getBool("fukuii.network.engine-api.enabled") }),
        field("fukuii.network.engine-api.port", "Port", "The consensus client's --execution-endpoint.", { show: () => getBool("fukuii.network.engine-api.enabled") }),
        field("fukuii.network.engine-api.jwt-secret-path", "JWT secret file", "Unset: <datadir>/jwt.hex, created on first start. Give your consensus client the same file.", { placeholder: "<datadir>/jwt.hex", show: () => getBool("fukuii.network.engine-api.enabled") })
      ),
      group(
        "Mining",
        "ETC proof of work only. ETH-family chains produce blocks through the consensus client.",
        field("fukuii.mining.mining-enabled", "Mine blocks", "Runs the Ethash miner and serves eth_getWork to external miners."),
        field("fukuii.mining.coinbase", "Coinbase (reward address)", "20-byte address, with or without 0x.", { show: () => getBool("fukuii.mining.mining-enabled") }),
        field("fukuii.mining.notify-urls", "Work notification URLs", 'HTTP endpoints posted every new work package, e.g. ["http://127.0.0.1:8888/work"].', { show: () => getBool("fukuii.mining.mining-enabled") })
      ),
      group(
        "Observability",
        null,
        field("logging.logs-level", "Log level", "ERROR keeps logs quiet; INFO shows sync progress.", { kind: "select", options: [["ERROR", "ERROR"], ["WARN", "WARN"], ["INFO", "INFO"], ["DEBUG", "DEBUG"]] }),
        field("logging.json-output", "JSON logs", "Structured logs for Loki, Elastic or Datadog."),
        field("fukuii.metrics.enabled", "Prometheus metrics", null),
        field("fukuii.metrics.interface", "Metrics interface", null, { show: () => getBool("fukuii.metrics.enabled") }),
        field("fukuii.metrics.port", "Metrics port", null, { show: () => getBool("fukuii.metrics.enabled") }),
        field("fukuii.metrics.allow-insecure-bind", "Allow plaintext metrics off loopback", null, { show: () => getBool("fukuii.metrics.enabled") && !isLoopback(getText("fukuii.metrics.interface")) }),
        launcherField("Terminal UI", "Adds --tui: a live dashboard of peers, sync and alerts in the terminal.", h("label", { class: "fkc-switch" }, tui, h("span", { class: "fkc-slider" })))
      )
    );

    // Family-specific groups
    const engine = container.children[4],
      mining = container.children[5];
    visibility.push({ el: engine, show: () => isEth() || getBool("fukuii.network.engine-api.enabled") });
    visibility.push({ el: mining, show: () => isEtc() || getBool("fukuii.mining.mining-enabled") });
  }

  function isLoopback(addr) {
    const a = String(addr || "").trim().toLowerCase();
    return a === "localhost" || a === "::1" || a === "[::1]" || /^127\.\d+\.\d+\.\d+$/.test(a);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // All-settings view
  // ---------------------------------------------------------------------------------------------------------------

  let explorerFilter = { q: "", changedOnly: false };

  function renderExplorer(container) {
    container.replaceChildren();
    const search = h("input", {
      type: "search",
      class: "fkc-search",
      placeholder: `Search ${SETTINGS.length} settings by key or description…`,
      "aria-label": "Search settings",
      value: explorerFilter.q,
      oninput: (e) => {
        explorerFilter.q = e.target.value;
        filterExplorer(list);
      },
    });
    const changedOnly = h("input", {
      type: "checkbox",
      onchange: (e) => {
        explorerFilter.changedOnly = e.target.checked;
        filterExplorer(list);
      },
    });
    changedOnly.checked = explorerFilter.changedOnly;
    const bar = h("div", { class: "fkc-explorer-bar" }, search, h("label", { class: "fkc-inline" }, changedOnly, " Changed only"));
    const list = h("div", { class: "fkc-explorer" });

    const bySection = {};
    for (const s of SETTINGS) (bySection[s.file] = bySection[s.file] || []).push(s);
    const order = Object.keys(SECTIONS).filter((f) => bySection[f]).concat(Object.keys(bySection).filter((f) => !SECTIONS[f]));
    for (const file of order) {
      const [title, intro] = SECTIONS[file] || [file, ""];
      const det = h("details", { class: "fkc-section", "data-file": file }, h("summary", null, h("span", { class: "fkc-section-title" }, title), h("span", { class: "fkc-section-meta" }, h("span", { class: "fkc-count" }), " · ", h("code", null, file)), intro ? h("span", { class: "fkc-section-intro" }, intro) : null));
      for (const s of bySection[file]) det.append(settingRow(s));
      list.append(det);
    }
    container.append(bar, list);
    filterExplorer(list);
  }

  function settingRow(s) {
    const short = s.key.split(".").slice(-2).join(".");
    const doc = s.doc ? h("details", { class: "fkc-doc" }, h("summary", null, firstSentence(s.doc)), h("pre", null, s.doc)) : h("div", { class: "fkc-doc fkc-doc-none" }, "No description in conf/base.");
    const def = defaultLit(s.key);
    return h(
      "div",
      { class: "fkc-setting", "data-key": s.key, "data-search": (s.key + " " + s.doc).toLowerCase() },
      h(
        "div",
        { class: "fkc-setting-head" },
        h("span", { class: "fkc-setting-name" }, short),
        h("span", { class: "fkc-type fkc-type-" + s.type }, s.type),
        s.extra ? h("span", { class: "fkc-type fkc-type-unset", title: "Read by the node but unset in conf/base" }, "unset by default") : null,
        s.env ? h("span", { class: "fkc-type fkc-type-env", title: "Environment variable that overrides the default" }, "$" + s.env) : null,
        h("code", { class: "fkc-setting-key" }, s.key)
      ),
      doc,
      h("div", { class: "fkc-setting-edit" }, control(s.key), h("span", { class: "fkc-default", title: "Default for this network" }, "default ", h("code", null, def)), h("button", { class: "fkc-reset", type: "button", title: "Back to the default", onclick: () => reset(s.key) }, "↺"))
    );
  }

  // The topic sentence of a conf comment: its first paragraph, cut where a line ends a sentence or the next line
  // starts a new one (the comments are wrapped by hand, often without a full stop).
  function firstSentence(doc) {
    const lines = doc.split(/\n\s*\n/)[0].split("\n").map((l) => l.trim());
    let acc = lines[0] || "";
    for (const l of lines.slice(1)) {
      if (/[.:;]$/.test(acc) || /^[A-Z`"-]/.test(l)) break;
      acc += " " + l;
    }
    const flat = acc.replace(/\s+/g, " ").trim();
    const m = flat.match(/^(.{20,160}?[.:;])(\s|$)/);
    return m ? m[1] : flat.length > 160 ? flat.slice(0, 157) + "…" : flat;
  }

  function filterExplorer(list) {
    const q = explorerFilter.q.trim().toLowerCase();
    const terms = q.split(/\s+/).filter(Boolean);
    list.querySelectorAll(".fkc-section").forEach((sec) => {
      let shown = 0;
      sec.querySelectorAll(".fkc-setting").forEach((row) => {
        const ok = terms.every((t) => row.dataset.search.includes(t)) && (!explorerFilter.changedOnly || row.dataset.key in state.values);
        row.hidden = !ok;
        if (ok) shown++;
      });
      sec.hidden = shown === 0;
      sec.querySelector(".fkc-count").textContent = shown + (shown === 1 ? " setting" : " settings");
      if (terms.length || explorerFilter.changedOnly) sec.open = shown > 0;
    });
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Checks: the node's own start-up refusals first, then advice
  // ---------------------------------------------------------------------------------------------------------------

  function checks() {
    const out = [];
    const err = (msg, fix) => out.push({ level: "error", msg, fix });
    const warn = (msg, fix) => out.push({ level: "warn", msg, fix });
    const info = (msg, fix) => out.push({ level: "info", msg, fix });

    const listeners = [
      ["JSON-RPC HTTP", "fukuii.network.rpc.http", getBool("fukuii.network.rpc.http.enabled")],
      ["JSON-RPC WebSocket", "fukuii.network.rpc.ws", getBool("fukuii.network.rpc.ws.enabled")],
      ["Engine API", "fukuii.network.engine-api", getBool("fukuii.network.engine-api.enabled")],
      ["Metrics", "fukuii.metrics", getBool("fukuii.metrics.enabled")],
    ];
    for (const [name, p, on] of listeners) {
      if (!on) continue;
      const iface = getText(p + ".interface");
      if (!isLoopback(iface) && !getBool(p + ".tls.enabled") && !getBool(p + ".allow-insecure-bind"))
        err(`${name} binds ${iface} without TLS: the node refuses to start. Enable TLS (see TLS Operations) or allow plaintext explicitly.`, {
          label: "Allow plaintext",
          apply: () => set(p + ".allow-insecure-bind", "true"),
        });
      if (getBool(p + ".tls.enabled") && getText(p + ".tls.profile") === "")
        err(`${name} has TLS on but no tls.profile: name a profile under fukuii.tls.profiles.`);
    }

    for (const t of ["http", "ws"]) {
      const on = getBool(`fukuii.network.rpc.${t}.enabled`);
      if (!on) continue;
      const exposed = !isLoopback(getText(`fukuii.network.rpc.${t}.interface`));
      const bad = apisFor(t).filter((a) => SENSITIVE_APIS.includes(a));
      if (exposed && bad.length)
        warn(`${t === "http" ? "HTTP" : "WebSocket"} serves ${bad.join(", ")} beyond loopback. Anyone who reaches the port can use them.`, {
          label: "Remove them",
          apply: () => set(`fukuii.network.rpc.${t}.apis`, JSON.stringify(apisFor(t).filter((a) => !SENSITIVE_APIS.includes(a)).join(","))),
        });
    }
    if (getText("fukuii.network.rpc.http.cors-allowed-origins").includes("*") || get("fukuii.network.rpc.http.cors-allowed-origins").includes('"*"'))
      warn('CORS allows any origin ("*"): any web page the user visits can call the RPC endpoint from their browser.');

    if (isEth()) {
      if (!getBool("fukuii.network.engine-api.enabled"))
        err(`${NETWORKS[state.network].label} is proof of stake: without the Engine API no consensus client can drive the node and it will not follow the chain.`, {
          label: "Enable Engine API",
          apply: () => reset("fukuii.network.engine-api.enabled"),
        });
      if (getBool("fukuii.mining.mining-enabled"))
        err("Mining is enabled on an ETH-family chain: blocks come from the consensus client, not from Ethash.", {
          label: "Disable mining",
          apply: () => set("fukuii.mining.mining-enabled", "false"),
        });
      if (getText("fukuii.mining.protocol") !== "engine-api")
        warn('mining.protocol is not "engine-api": proof-of-stake headers would fail proof-of-work validation.', {
          label: "Restore preset",
          apply: () => reset("fukuii.mining.protocol"),
        });
    }

    if (getBool("fukuii.mining.mining-enabled") && isEtc()) {
      const cb = getText("fukuii.mining.coinbase").trim();
      if (cb === "" || /^(0x)?0011223344556677889900112233445566778899$/i.test(cb)) err("Mining is on but the coinbase is unset or the placeholder: set the address that receives block rewards.");
      else if (!/^(0x)?[0-9a-fA-F]{40}$/.test(cb)) err("The coinbase is not a 20-byte hex address.");
    }

    const minOut = +getText("fukuii.network.peer.min-outgoing-peers"),
      maxOut = +getText("fukuii.network.peer.max-outgoing-peers"),
      maxIn = +getText("fukuii.network.peer.max-incoming-peers");
    if (minOut > maxOut) err("Minimum outgoing peers is above the maximum.");
    if (maxIn < minOut) warn("Maximum incoming peers is below minimum outgoing peers: across the network, nodes would want more outgoing slots than others offer.");
    if (maxOut + maxIn < 10) warn("Fewer than 10 peer slots in total: sync will be slow and fragile.");

    const ports = [];
    const addPort = (name, key, on) => on && ports.push([name, getText(key)]);
    addPort("P2P", "fukuii.network.server-address.port", true);
    addPort("JSON-RPC HTTP", "fukuii.network.rpc.http.port", getBool("fukuii.network.rpc.http.enabled"));
    addPort("WebSocket", "fukuii.network.rpc.ws.port", getBool("fukuii.network.rpc.ws.enabled"));
    addPort("Engine API", "fukuii.network.engine-api.port", getBool("fukuii.network.engine-api.enabled"));
    addPort("Metrics", "fukuii.metrics.port", getBool("fukuii.metrics.enabled"));
    const seen = {};
    for (const [name, port] of ports) {
      if (!/^\d+$/.test(port) || +port < 1 || +port > 65535) err(`${name} port "${port}" is not a port number.`);
      else if (seen[port]) err(`${name} and ${seen[port]} both use TCP port ${port}.`);
      else seen[port] = name;
    }

    const prune = getText("fukuii.pruning.mode");
    if (prune === "archive" && getBool("fukuii.sync.do-snap-sync"))
      warn("Archive pruning with SNAP sync keeps historical state only from the SNAP pivot onward. For state at every block, turn SNAP off and sync from genesis.", {
        label: "Turn SNAP off",
        apply: () => set("fukuii.sync.do-snap-sync", "false"),
      });
    if ("fukuii.pruning.mode" in state.values) info("Changing pruning.mode on an existing datadir needs a fresh database.");
    if ("fukuii.sync.snap-sync.storage-scheme" in state.values) info("Changing the storage scheme on an existing datadir needs a fresh sync.");

    const hist = getText("fukuii.history.chain");
    const GETH_ALIASES = { all: "none", postmerge: "merge", postprague: "prague", postosaka: "osaka" };
    const point = GETH_ALIASES[hist] || hist;
    if (point && !["none", "pivot"].includes(point) && !/^\d+:0x[0-9a-fA-F]{64}$/.test(point) && !(HISTORY_POINTS[state.network] || []).includes(point))
      err(`history.chain = "${hist}": ${NETWORKS[state.network].label} names no such point (it has ${(HISTORY_POINTS[state.network] || []).join(", ") || "none"}), so the node refuses to start. Use none, pivot or "<number>:<hash>".`, {
        label: "Keep everything",
        apply: () => reset("fukuii.history.chain"),
      });
    if (hist && hist !== "none") {
      if (isEtc()) warn("History expiry on ETC: there is no era1 archive to restore pruned history from, and a pruned node serves nodes syncing from genesis poorly. A prune is one-way.");
      else info("History expiry is one-way: pruned bodies and receipts come back only by syncing again.");
      if (hist === "pivot" && !getBool("fukuii.sync.do-snap-sync")) err('history.chain = "pivot" needs a SNAP pivot: with SNAP off the node refuses to start (unless a checkpoint is imported).');
    }

    if (getBool("fukuii.network.peer.node-allowlist.enabled")) {
      const nodes = get("fukuii.network.peer.node-allowlist.nodes");
      if ((nodes === "[]" || nodes === "null") && getText("fukuii.network.peer.node-allowlist.file") === "")
        warn("The node allowlist is on but lists no nodes and no file: no peer will be admitted.");
      info("With the node allowlist on, discovery and DNS seeding do not run and no UDP port is bound.");
    }

    if (!getBool("fukuii.network.discovery.discovery-enabled") && !getBool("fukuii.network.peer.node-allowlist.enabled"))
      info("Discovery is off: peers come only from bootstrap nodes, static-nodes.json and peers remembered from earlier runs.");

    const jwtPath = getText("fukuii.network.engine-api.jwt-secret-path");
    if (getBool("fukuii.network.engine-api.enabled") && jwtPath)
      warn(`The JWT secret ${jwtPath} must exist before the node starts: a configured path is never created (only the default <datadir>/jwt.hex is). Create it with \`openssl rand -hex 32 | tr -d '\\n' > ${jwtPath} && chmod 600 ${jwtPath}\`, or clear the setting.`, {
        label: "Use <datadir>/jwt.hex",
        apply: () => reset("fukuii.network.engine-api.jwt-secret-path"),
      });

    if (state.launcher.target === "docker") {
      const dd = getText("fukuii.datadir");
      if ("fukuii.datadir" in state.values && !dd.startsWith("/"))
        err(`In Docker the datadir must be an absolute path inside the container (the data volume is mounted there); "${dd}" is not.`, {
          label: "Use /app/data",
          apply: () => reset("fukuii.datadir"),
        });
      for (const [name, p, on] of listeners.slice(0, 3)) {
        if (on && isLoopback(getText(p + ".interface")))
          info(`In Docker, ${name} on localhost is reachable only inside the container. To use it from the host, bind 0.0.0.0 and publish the port as 127.0.0.1:<port>${p.endsWith("engine-api") ? " (or run the consensus client in the container's network)" : ""}.`, {
            label: "Bind 0.0.0.0",
            apply: () => {
              state.values[p + ".interface"] = '"0.0.0.0"';
              set(p + ".allow-insecure-bind", "true");
            },
          });
      }
    }

    const heapG = parseInt(state.launcher.heap || "3", 10);
    const budget = +getText("fukuii.db.rocksdb.memory-budget") || 0;
    if (state.network === "eth" && heapG < 8) info("conf/base/db.conf sizes ETH mainnet at an 8 GiB heap on a 16 GiB host.", { label: "Use 8 GiB", apply: () => ((state.launcher.heap = "8g"), changed()) });
    if (budget && budget / GiB > heapG * 1.5) info(`The RocksDB budget (${(budget / GiB).toFixed(1)} GiB) is large next to the heap; check the host has room for both plus the page cache.`);

    if (Object.keys(state.unknown).length) info(`${Object.keys(state.unknown).length} imported key(s) are not in the schema; they are kept as they were and marked in the file.`);
    return out;
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Output: the .conf file and the start command
  // ---------------------------------------------------------------------------------------------------------------

  let annotate = true;

  function confText() {
    const net = state.network;
    const n = NETWORKS[net];
    const ex = EXAMPLES.find((e) => e.id === state.example);
    const lines = [];
    lines.push("# Fukuii node configuration, made with the configurator: https://docs.fukuii.com/tools/configurator/");
    lines.push(`# Network: ${n.label} (chain id ${n.chainId})${ex ? "   Started from: " + ex.title : ""}`);
    lines.push("#");
    lines.push("# Start the node with this file and no network argument (the include below selects the network):");
    lines.push("#   " + startCommand("bin", true));
    lines.push("# Only the settings that differ from the preset are below; every other one keeps its shipped default.");
    lines.push("");
    lines.push(`include classpath("conf/${net}.conf")`);

    const entries = Object.entries(state.values)
      .filter(([k]) => k !== "fukuii.blockchains.network")
      .concat(Object.entries(state.unknown).map(([k, v]) => [k, v, true]));
    if (!entries.length) {
      lines.push("");
      lines.push("# No changes: this file runs the preset as shipped.");
      return lines.join("\n") + "\n";
    }

    const tree = {};
    for (const [k, v, unknown] of entries) {
      const parts = k.split(".");
      let node = tree;
      for (let i = 0; i < parts.length - 1; i++) {
        const p = parts[i];
        if (!node[p] || node[p].__leaf) node[p] = {};
        node = node[p];
      }
      node[parts[parts.length - 1]] = { __leaf: true, key: k, lit: v, unknown };
    }

    const emit = (name, node, indent) => {
      const pad = "  ".repeat(indent);
      if (node.__leaf) {
        if (annotate || node.unknown) {
          const s = BY_KEY[node.key];
          if (node.unknown) lines.push(`${pad}# not in the configurator's schema: kept as imported`);
          else if (s) {
            const d = s.doc ? firstSentence(s.doc) : "";
            if (d) lines.push(`${pad}# ${d}`);
            lines.push(`${pad}# default: ${defaultLit(node.key)}`);
          }
        }
        lines.push(`${pad}${name} = ${node.lit}`);
        return;
      }
      // Fold single-child chains: rpc { http { ... } } -> rpc.http { ... }
      let label = name;
      let cur = node;
      while (true) {
        const ks = Object.keys(cur);
        if (ks.length === 1 && !cur[ks[0]].__leaf && indent > 0) {
          label += "." + ks[0];
          cur = cur[ks[0]];
        } else break;
      }
      const ks = Object.keys(cur);
      if (ks.length === 1 && cur[ks[0]].__leaf && indent > 0) return emit(label + "." + ks[0], cur[ks[0]], indent);
      lines.push(`${pad}${label} {`);
      const sorted = ks.sort((a, b) => (cur[a].__leaf === cur[b].__leaf ? a.localeCompare(b) : cur[a].__leaf ? -1 : 1));
      sorted.forEach((k, i) => {
        if (i > 0 && (annotate || !cur[k].__leaf || !cur[sorted[i - 1]].__leaf)) lines.push("");
        emit(k, cur[k], indent + 1);
      });
      lines.push(`${pad}}`);
    };
    for (const top of Object.keys(tree).sort((a, b) => (a === "fukuii" ? -1 : b === "fukuii" ? 1 : a.localeCompare(b)))) {
      lines.push("");
      emit(top, tree[top], 0);
    }
    return lines.join("\n") + "\n";
  }

  function fileName() {
    const ex = state.example ? "-" + state.example.replace(/^(etc|eth|mordor|sepolia)-/, "") : "";
    return `fukuii-${state.network}${ex}.conf`;
  }

  function startCommand(target, oneLine) {
    const L = state.launcher;
    const f = fileName();
    const args = [];
    if (target === "docker") {
      const p2p = getText("fukuii.network.server-address.port");
      const disc = getText("fukuii.network.discovery.port");
      const publish = [`-p ${p2p}:${p2p}/tcp`, `-p ${disc}:${disc}/udp`];
      const pub = (key, on) => {
        const port = getText(key);
        if (on) publish.push(`-p 127.0.0.1:${port}:${port}`);
      };
      pub("fukuii.network.rpc.http.port", getBool("fukuii.network.rpc.http.enabled") && !isLoopback(getText("fukuii.network.rpc.http.interface")));
      pub("fukuii.network.rpc.ws.port", getBool("fukuii.network.rpc.ws.enabled") && !isLoopback(getText("fukuii.network.rpc.ws.interface")));
      pub("fukuii.network.engine-api.port", getBool("fukuii.network.engine-api.enabled") && !isLoopback(getText("fukuii.network.engine-api.interface")));
      pub("fukuii.metrics.port", getBool("fukuii.metrics.enabled") && !isLoopback(getText("fukuii.metrics.interface")));
      // The data volume goes where the node writes: the configured datadir, else the image's /app/data.
      const dd = "fukuii.datadir" in state.values ? getText("fukuii.datadir") : "/app/data";
      const mounts = [`-v fukuii-data:${dd}`, `-v "$PWD/${f}":/app/conf/node.conf:ro`];
      const jwt = getText("fukuii.network.engine-api.jwt-secret-path");
      if (getBool("fukuii.network.engine-api.enabled") && jwt) mounts.push(`-v "$PWD/jwt.hex":${jwt}:ro`);
      const parts = ["docker run -d --name fukuii", ...publish, ...mounts, "ghcr.io/chippr-robotics/fukuii:latest"];
      if (L.heap) parts.push(`-J-Xmx${L.heap}`);
      parts.push("-Dconfig.file=/app/conf/node.conf", "-Dlogback.configurationFile=/app/conf/logback.xml");
      if (L.tui) parts.push("--tui");
      return oneLine ? parts.join(" ") : parts.join(" \\\n  ");
    }
    args.push("bin/fukuii");
    if (L.heap) args.push(`-J-Xmx${L.heap}`);
    args.push(`-Dconfig.file="$PWD/${f}"`);
    if (L.tui) args.push("--tui");
    return args.join(" ");
  }

  function startText() {
    const L = state.launcher;
    const parts = [];
    if (L.target === "docker") {
      parts.push("# Docker: the data volume is mounted at the datadir (the image's is /app/data), so the chain and node key survive the container.");
      parts.push(startCommand("docker"));
      if (L.tui) parts.push("\n# --tui needs a terminal: use `docker run -it` instead of -d.");
    } else {
      parts.push("# From the unpacked release (or after `sbt dist`), with the file in the current directory:");
      parts.push(startCommand("bin"));
      parts.push("");
      parts.push("# No network argument: `bin/fukuii <network> -Dconfig.file=…` loads conf/<network>.conf in place of this file.");
    }
    if (isEth() && getBool("fukuii.network.engine-api.enabled")) {
      const port = getText("fukuii.network.engine-api.port");
      const own = getText("fukuii.network.engine-api.jwt-secret-path");
      const net = state.network === "eth" ? "mainnet" : state.network;
      // A devnet is no Lighthouse built-in: its testnet directory is the published metadata (ethpandaops/hegota-devnets).
      const lhNet = state.network === "hegota-devnet-0" ? "--testnet-dir <hegota-devnets/network-configs/devnet-0/metadata>" : `--network ${net}`;
      const cl = (endpoint, jwt) => `lighthouse bn ${lhNet} --execution-endpoint ${endpoint} --execution-jwt ${jwt} --checkpoint-sync-url <a checkpoint sync provider>`;
      parts.push("");
      if (own) {
        parts.push("# Create the JWT secret first: a configured jwt-secret-path is never created by the node.");
        parts.push(L.target === "docker" ? "openssl rand -hex 32 | tr -d '\\n' > jwt.hex && chmod 600 jwt.hex" : `openssl rand -hex 32 | tr -d '\\n' > ${own} && chmod 600 ${own}`);
        parts.push("");
      }
      parts.push("# Then point the consensus client at the Engine API, e.g. Lighthouse:");
      if (L.target === "docker") {
        const dd = "fukuii.datadir" in state.values ? getText("fukuii.datadir") : "/app/data";
        if (!own) {
          parts.push(`# The node creates ${dd}/jwt.hex on its first start; copy it out for a consensus client on the host:`);
          parts.push(`docker cp fukuii:${dd}/jwt.hex ./jwt.hex`);
        }
        if (isLoopback(getText("fukuii.network.engine-api.interface"))) {
          parts.push("# The Engine API is on the container's loopback: run the consensus client in the container's network namespace");
          parts.push(`docker run -d --network container:fukuii -v "$PWD/jwt.hex":/jwt.hex:ro sigp/lighthouse ${cl(`http://127.0.0.1:${port}`, "/jwt.hex")}`);
        } else parts.push(cl(`http://127.0.0.1:${port}`, "./jwt.hex"));
      } else parts.push(cl(`http://127.0.0.1:${port}`, own || "<datadir>/jwt.hex"));
    }
    return parts.join("\n");
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Import
  // ---------------------------------------------------------------------------------------------------------------

  // A subset of HOCON: comments, includes, nested objects, dotted keys, `=`/`:`, multi-line arrays. Enough for
  // configuration files people write by hand; substitutions and object concatenation are kept as text.
  function parseHocon(src) {
    const result = { network: null, values: {} };
    const stack = [];
    let pending = null; // multi-line value: {key, text, depth}
    const stripComment = (line) => {
      let inStr = false;
      for (let i = 0; i < line.length; i++) {
        const c = line[i];
        if (c === '"' && line[i - 1] !== "\\") inStr = !inStr;
        if (!inStr && (c === "#" || (c === "/" && line[i + 1] === "/"))) return line.slice(0, i);
      }
      return line;
    };
    const depthOf = (s) => {
      let d = 0,
        inStr = false;
      for (let i = 0; i < s.length; i++) {
        const c = s[i];
        if (c === '"' && s[i - 1] !== "\\") inStr = !inStr;
        if (!inStr && (c === "[" || c === "{")) d++;
        if (!inStr && (c === "]" || c === "}")) d--;
      }
      return d;
    };
    // One frame per opened object, whatever its dotted name (`network.rpc {` opens one frame of two segments).
    const path = (k) => stack.flat().concat(k.split(".").map((p) => p.replace(/^"|"$/g, ""))).join(".");
    for (const raw of src.split(/\r?\n/)) {
      let line = stripComment(raw).trim();
      if (pending) {
        pending.text += "\n" + line;
        if (depthOf(pending.text) <= 0) {
          result.values[pending.key] = pending.text.trim();
          pending = null;
        }
        continue;
      }
      if (!line) continue;
      const inc = line.match(/^include\s+(?:required\()?(?:classpath\(|file\()?"([^"]+)"/);
      if (inc) {
        const m = inc[1].match(/(?:^|\/)([a-z][a-z0-9-]*)\.conf$/);
        if (m && NETWORKS[m[1]]) result.network = m[1];
        continue;
      }
      while (line.startsWith("}")) {
        stack.pop();
        line = line.slice(1).trim();
      }
      if (!line) continue;
      const open = line.match(/^("?[\w.\-"]+"?)\s*[=:]?\s*\{\s*(.*)$/);
      if (open && !/^[\w.\-"]+\s*[=:]\s*[^{]/.test(line)) {
        stack.push(open[1].replace(/"/g, "").split("."));
        let rest = open[2].trim();
        // one-line object: a { b = 1 }
        while (rest && rest !== "}") {
          const kv = rest.match(/^([\w.\-"]+)\s*[=:]\s*("(?:[^"\\]|\\.)*"|[^,}\s]+)\s*,?\s*(.*)$/);
          if (!kv) break;
          result.values[path(kv[1])] = kv[2];
          rest = kv[3].trim();
        }
        if (rest.startsWith("}")) stack.pop();
        continue;
      }
      const kv = line.match(/^("?[\w.\-"]+"?)\s*(?:=|:|\+=)\s*(.*)$/);
      if (kv) {
        let v = kv[2].trim().replace(/,$/, "");
        let closes = 0;
        while (v.endsWith("}") && depthOf(v) < 0) {
          v = v.slice(0, -1).trim();
          closes++;
        }
        if (depthOf(v) > 0) pending = { key: path(kv[1]), text: v };
        else result.values[path(kv[1])] = v;
        for (let i = 0; i < closes; i++) stack.pop();
      }
    }
    return result;
  }

  function importText(src) {
    const parsed = parseHocon(src);
    const netFromKey = parsed.values["fukuii.blockchains.network"];
    const net = parsed.network || (netFromKey && NETWORKS[text(norm(netFromKey))] ? text(norm(netFromKey)) : state.network);
    const launcher = state.launcher;
    state = blankState(net);
    state.launcher = launcher;
    let known = 0,
      unknown = 0;
    for (const [k, v] of Object.entries(parsed.values)) {
      if (k === "fukuii.blockchains.network") continue;
      if (BY_KEY[k]) {
        const n = norm(v, BY_KEY[k].type);
        if (n !== defaultLit(k)) state.values[k] = n;
        known++;
      } else {
        state.unknown[k] = v;
        unknown++;
      }
    }
    rebuild();
    toast(`Imported ${known} setting${known === 1 ? "" : "s"} for ${NETWORKS[net].label}${unknown ? `; ${unknown} not in the schema, kept as-is` : ""}.`);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Shell
  // ---------------------------------------------------------------------------------------------------------------

  let els = {};
  let activeTab = "essentials";
  let outTab = "conf";

  function toast(msg) {
    const t = h("div", { class: "fkc-toast", role: "status" }, msg);
    root.append(t);
    setTimeout(() => t.classList.add("fkc-toast-out"), 2000);
    setTimeout(() => t.remove(), 2500);
  }

  function applyExample(ex) {
    const keepTarget = state.launcher.target;
    state = blankState(ex.network);
    state.example = ex.id;
    state.launcher = Object.assign({ heap: "", tui: false, target: keepTarget }, ex.launcher);
    for (const [k, v] of Object.entries(ex.values)) {
      const n = norm(v, BY_KEY[k] ? BY_KEY[k].type : "string");
      if (n !== defaultLit(k)) state.values[k] = n;
    }
    rebuild();
    toast(`Loaded “${ex.title}”. Adjust anything below; the file updates as you go.`);
  }

  function switchNetwork(net) {
    const prevFamily = family();
    // Keep the operator's choices; drop values that merely restated the old preset.
    const kept = {};
    for (const [k, v] of Object.entries(state.values)) if (v !== defaultLit(k, net)) kept[k] = v;
    state.network = net;
    state.values = kept;
    if (NETWORKS[net].family !== prevFamily) {
      for (const k of ["fukuii.mining.mining-enabled", "fukuii.mining.coinbase", "fukuii.network.engine-api.enabled", "fukuii.mining.protocol", "fukuii.sync.do-snap-sync", "fukuii.sync.snap-sync.storage-scheme", "fukuii.history.chain"]) delete state.values[k];
    }
    rebuild();
  }

  function rebuild() {
    controls.length = 0;
    visibility.length = 0;
    renderExamples();
    renderEssentials(els.essentials);
    if (els.explorer.dataset.built) renderExplorer(els.explorer);
    changed();
  }

  function changed() {
    syncControls();
    const issues = checks();
    renderIssues(issues);
    renderOutput();
    const n = Object.keys(state.values).length + Object.keys(state.unknown).length;
    els.changedCount.textContent = n ? String(n) : "";
    els.changedCount.hidden = !n;
    renderChanges();
    if (els.explorer.dataset.built && explorerFilter.changedOnly) filterExplorer(els.explorer.querySelector(".fkc-explorer"));
    root.querySelectorAll(".fkc-example").forEach((c) => c.classList.toggle("fkc-example-active", c.dataset.id === state.example));
    persist();
  }

  function renderIssues(issues) {
    const box = els.issues;
    box.replaceChildren();
    const errors = issues.filter((i) => i.level === "error").length;
    const warns = issues.filter((i) => i.level === "warn").length;
    els.status.className = "fkc-status " + (errors ? "fkc-status-error" : warns ? "fkc-status-warn" : "fkc-status-ok");
    els.status.textContent = errors ? `${errors} problem${errors > 1 ? "s" : ""} would stop the node` : warns ? `Starts, with ${warns} warning${warns > 1 ? "s" : ""}` : "Ready to start";
    for (const i of issues) {
      box.append(
        h(
          "li",
          { class: "fkc-issue fkc-issue-" + i.level },
          h("span", { class: "fkc-issue-icon", "aria-hidden": "true" }, i.level === "error" ? "✕" : i.level === "warn" ? "!" : "i"),
          h("span", { class: "fkc-issue-msg" }, i.msg),
          i.fix ? h("button", { type: "button", class: "fkc-btn fkc-btn-small", onclick: () => i.fix.apply() }, i.fix.label) : null
        )
      );
    }
  }

  function highlight(src) {
    const esc = (s) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
    return src
      .split("\n")
      .map((line) => {
        const m = line.match(/^(\s*)(#.*)$/);
        if (m) return m[1] + `<span class="fkc-hl-c">${esc(m[2])}</span>`;
        const inc = line.match(/^(include)(\s.*)$/);
        if (inc) return `<span class="fkc-hl-k">${inc[1]}</span>${esc(inc[2]).replace(/(&quot;|")([^"]*)(")/, '<span class="fkc-hl-s">"$2"</span>')}`;
        const kv = line.match(/^(\s*)([\w.\-]+)( = )(.*)$/);
        if (kv) return `${kv[1]}<span class="fkc-hl-p">${esc(kv[2])}</span>${kv[3]}<span class="${/^"/.test(kv[4]) ? "fkc-hl-s" : "fkc-hl-v"}">${esc(kv[4])}</span>`;
        const blk = line.match(/^(\s*)([\w.\-]+)( \{)$/);
        if (blk) return `${blk[1]}<span class="fkc-hl-o">${esc(blk[2])}</span>${blk[3]}`;
        if (line.trim().startsWith("$") || line.startsWith("bin/") || line.startsWith("docker") || line.startsWith("lighthouse")) return `<span class="fkc-hl-v">${esc(line)}</span>`;
        return esc(line);
      })
      .join("\n");
  }

  function renderOutput() {
    const src = outTab === "conf" ? confText() : startText();
    els.code.innerHTML = highlight(src);
    els.code.dataset.raw = src;
    els.filename.textContent = outTab === "conf" ? fileName() : "start command";
    els.download.hidden = outTab !== "conf";
  }

  function renderChanges() {
    const box = els.changes;
    box.replaceChildren();
    const entries = Object.entries(state.values);
    const unknown = Object.entries(state.unknown);
    if (!entries.length && !unknown.length) {
      box.append(h("p", { class: "fkc-empty" }, `Nothing changed: the file runs the ${NETWORKS[state.network].label} preset as shipped. Pick an example or edit a setting.`));
      return;
    }
    const table = h("table", { class: "fkc-changes" }, h("thead", null, h("tr", null, h("th", null, "Setting"), h("th", null, "Default"), h("th", null, "Yours"), h("th", null, ""))));
    const tb = h("tbody");
    for (const [k, v] of entries.sort())
      tb.append(h("tr", null, h("td", null, h("code", null, k)), h("td", null, h("code", null, defaultLit(k))), h("td", null, h("code", { class: "fkc-yours" }, v)), h("td", null, h("button", { class: "fkc-reset", type: "button", title: "Back to the default", onclick: () => reset(k) }, "↺"))));
    for (const [k, v] of unknown)
      tb.append(h("tr", null, h("td", null, h("code", null, k)), h("td", null, h("em", null, "not in schema")), h("td", null, h("code", { class: "fkc-yours" }, v)), h("td", null, h("button", { class: "fkc-reset", type: "button", title: "Remove", onclick: () => (delete state.unknown[k], changed()) }, "✕"))));
    table.append(tb);
    box.append(table);
  }

  function renderExamples() {
    const strip = els.examples;
    strip.replaceChildren();
    for (const ex of EXAMPLES) {
      const n = NETWORKS[ex.network];
      strip.append(
        h(
          "button",
          { type: "button", class: "fkc-example fkc-family-" + n.family, "data-id": ex.id, onclick: () => applyExample(ex), "aria-pressed": String(state.example === ex.id) },
          h("span", { class: "fkc-example-tag" }, ex.tag),
          h("span", { class: "fkc-example-title" }, ex.title),
          h("span", { class: "fkc-example-blurb" }, ex.blurb)
        )
      );
    }
  }

  function copy(textToCopy) {
    const done = () => toast("Copied to the clipboard.");
    if (navigator.clipboard && window.isSecureContext) navigator.clipboard.writeText(textToCopy).then(done, () => fallback());
    else fallback();
    function fallback() {
      const ta = h("textarea", { style: "position:fixed;opacity:0" });
      ta.value = textToCopy;
      document.body.append(ta);
      ta.select();
      document.execCommand("copy");
      ta.remove();
      done();
    }
  }

  function download() {
    const blob = new Blob([confText()], { type: "text/plain;charset=utf-8" });
    const a = h("a", { href: URL.createObjectURL(blob), download: fileName() });
    document.body.append(a);
    a.click();
    setTimeout(() => (URL.revokeObjectURL(a.href), a.remove()), 0);
  }

  function shell() {
    root.replaceChildren();
    const fileInput = h("input", {
      type: "file",
      accept: ".conf,.hocon,.txt",
      hidden: true,
      onchange: (e) => {
        const f = e.target.files[0];
        if (f) f.text().then(importText);
        e.target.value = "";
      },
    });
    const pasteBox = h("textarea", { class: "fkc-paste", rows: 8, placeholder: 'include classpath("conf/mordor.conf")\n\nfukuii {\n  network.rpc.http.port = 8545\n}', spellcheck: "false" });
    const importDialog = h(
      "dialog",
      { class: "fkc-dialog" },
      h("h3", null, "Import a configuration"),
      h("p", null, "Paste a .conf file or choose one. Settings the configurator knows are loaded into the form; anything else is kept verbatim. Substitutions and includes other than the network preset are not followed."),
      pasteBox,
      h(
        "div",
        { class: "fkc-dialog-actions" },
        h("button", { type: "button", class: "fkc-btn", onclick: () => fileInput.click() }, "Choose file…"),
        h("span", { class: "fkc-spacer" }),
        h("button", { type: "button", class: "fkc-btn fkc-btn-ghost", onclick: () => importDialog.close() }, "Cancel"),
        h("button", { type: "button", class: "fkc-btn fkc-btn-primary", onclick: () => (importText(pasteBox.value), importDialog.close()) }, "Import")
      )
    );
    fileInput.addEventListener("change", () => importDialog.open && importDialog.close());

    els.examples = h("div", { class: "fkc-examples", role: "list" });
    els.essentials = h("div", { class: "fkc-pane", id: "fkc-pane-essentials" });
    els.explorer = h("div", { class: "fkc-pane", id: "fkc-pane-explorer", hidden: true });
    els.changes = h("div", { class: "fkc-pane", id: "fkc-pane-changes", hidden: true });
    els.changedCount = h("span", { class: "fkc-badge", hidden: true });
    els.issues = h("ul", { class: "fkc-issues" });
    els.status = h("div", { class: "fkc-status" });
    els.code = h("pre", { class: "fkc-code", tabindex: "0" });
    els.filename = h("span", { class: "fkc-filename" });

    const tabs = [
      ["essentials", "Essentials"],
      ["explorer", `All settings (${SETTINGS.length})`],
      ["changes", "Changes"],
    ];
    const tabBar = h(
      "div",
      { class: "fkc-tabs", role: "tablist" },
      tabs.map(([id, label]) =>
        h(
          "button",
          {
            type: "button",
            role: "tab",
            class: "fkc-tab" + (id === activeTab ? " fkc-tab-active" : ""),
            "aria-selected": String(id === activeTab),
            "data-tab": id,
            onclick: (e) => {
              activeTab = id;
              tabBar.querySelectorAll(".fkc-tab").forEach((t) => {
                const on = t.dataset.tab === id;
                t.classList.toggle("fkc-tab-active", on);
                t.setAttribute("aria-selected", String(on));
              });
              els.essentials.hidden = id !== "essentials";
              els.explorer.hidden = id !== "explorer";
              els.changes.hidden = id !== "changes";
              if (id === "explorer" && !els.explorer.dataset.built) {
                els.explorer.dataset.built = "1";
                renderExplorer(els.explorer);
                syncControls();
              }
            },
          },
          label,
          id === "changes" ? els.changedCount : null
        )
      )
    );

    const outTabs = h(
      "div",
      { class: "fkc-outtabs", role: "tablist" },
      [["conf", "Config file"], ["start", "Start command"]].map(([id, label]) =>
        h(
          "button",
          {
            type: "button",
            role: "tab",
            class: "fkc-outtab" + (id === outTab ? " fkc-tab-active" : ""),
            "data-tab": id,
            onclick: () => {
              outTab = id;
              outTabs.querySelectorAll(".fkc-outtab").forEach((t) => t.classList.toggle("fkc-tab-active", t.dataset.tab === id));
              renderOutput();
            },
          },
          label
        )
      )
    );

    const target = h(
      "select",
      {
        "aria-label": "Run with",
        class: "fkc-target",
        onchange: (e) => {
          state.launcher.target = e.target.value;
          changed();
        },
      },
      h("option", { value: "bin" }, "Release launcher"),
      h("option", { value: "docker" }, "Docker")
    );
    target.value = state.launcher.target;

    const annotateBox = h("input", {
      type: "checkbox",
      onchange: (e) => {
        annotate = e.target.checked;
        renderOutput();
      },
    });
    annotateBox.checked = annotate;

    els.download = h("button", { type: "button", class: "fkc-btn fkc-btn-primary", onclick: download }, "Download");

    root.append(
      h(
        "div",
        { class: "fkc-top" },
        h("div", { class: "fkc-top-head" }, h("h2", null, "Start from an example"), h("div", { class: "fkc-top-actions" }, h("button", { type: "button", class: "fkc-btn", onclick: () => importDialog.showModal() }, "Import .conf"), h("button", { type: "button", class: "fkc-btn fkc-btn-ghost", onclick: () => { const t = state.launcher.target; state = blankState(state.network); state.launcher.target = t; rebuild(); toast("Back to the shipped defaults."); } }, "Reset to defaults"))),
        els.examples
      ),
      h(
        "div",
        { class: "fkc-main" },
        h("div", { class: "fkc-editor" }, tabBar, els.essentials, els.explorer, els.changes),
        h(
          "aside",
          { class: "fkc-output", "aria-label": "Generated configuration" },
          els.status,
          els.issues,
          h("div", { class: "fkc-output-card" }, h("div", { class: "fkc-output-head" }, outTabs, h("label", { class: "fkc-inline", title: "Run with" }, target)), els.code, h("div", { class: "fkc-output-foot" }, els.filename, h("label", { class: "fkc-inline" }, annotateBox, " Comments"), h("span", { class: "fkc-spacer" }), h("button", { type: "button", class: "fkc-btn", onclick: () => (copy(location.href), toast("Link copied: it opens this exact configuration.")) }, "Share link"), h("button", { type: "button", class: "fkc-btn", onclick: () => copy(els.code.dataset.raw) }, "Copy"), els.download))
        )
      ),
      importDialog,
      fileInput
    );
  }

  function start(schema) {
    const settings = schema.settings.slice();
    const have = new Set(settings.map((s) => s.key));
    for (const e of EXTRA) if (!have.has(e.key)) settings.push(Object.assign({ extra: true, line: 0 }, e));
    settings.sort((a, b) => a.key.localeCompare(b.key));
    SETTINGS = settings;
    BY_KEY = Object.fromEntries(settings.map((s) => [s.key, s]));
    PRESETS = schema.presets || {};
    HISTORY_POINTS = schema.historyPoints || {};
    const restored = restore();
    if (restored) state = restored;
    shell();
    rebuild();
  }

  fetch(root.dataset.schema)
    .then((r) => {
      if (!r.ok) throw new Error(r.status + " " + r.statusText);
      return r.json();
    })
    .then(start)
    .catch((e) => {
      root.replaceChildren(h("p", { class: "fkc-error" }, "Could not load the configuration schema (" + e.message + "). The ", h("a", { href: "../../runbooks/node-configuration/" }, "Node Configuration runbook"), " documents the same settings."));
    });
})();
