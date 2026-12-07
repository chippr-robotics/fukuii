// Extracts the node-configuration schema the docs configurator (docs/tools/configurator/) is built on.
//
// Reads the shipped defaults with the real Typesafe Config parser (unresolved, so a default such as
// ${fukuii.datadir}"/logs" keeps its substitution), walks every leaf under `fukuii` plus the top-level
// `logging` block, and writes one JSON record per setting: its path, the conf/base file it comes from, its
// value type, its default as HOCON, and the comment written above it. Chain parameter files
// (conf/base/chains/*, under fukuii.blockchains.<chain>) are consensus data, not node tuning, and are left out.
//
// Run through scripts/docs/config-schema.sh, which supplies the config jar; CI checks the output is current.
import com.typesafe.config.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

public class ConfigSchema {
  record Entry(String key, String file, int line, String type, String value, String doc, String env) {}

  static Config raw;
  static final List<Entry> out = new ArrayList<>();
  static final ConfigRenderOptions CONCISE = ConfigRenderOptions.concise().setJson(false);

  public static void main(String[] args) throws Exception {
    File base = new File(args[0]);
    ConfigParseOptions opts = ConfigParseOptions.defaults().setAllowMissing(false);
    Config fukuii = ConfigFactory.parseFile(new File(base, "fukuii.conf"), opts);
    Config logging = ConfigFactory.parseFile(new File(base, "logging.conf"), opts);
    Config hostFacts = ConfigFactory.parseMap(Map.of("user.home", "~"));
    ConfigResolveOptions lenient = ConfigResolveOptions.defaults().setUseSystemEnvironment(false).setAllowUnresolved(true);
    raw = fukuii.withFallback(logging);
    Config resolved = raw.withFallback(hostFacts).resolve(lenient);
    walk("fukuii", resolved.root().get("fukuii"));
    walk("logging", resolved.root().get("logging"));
    out.sort(Comparator.comparing(Entry::key));
    StringBuilder sb = new StringBuilder("{\n\"presets\": {\n");
    // The network presets (conf/<network>.conf) a generated file includes: what each sets over conf/base.
    File confDir = base.getParentFile();
    ConfigParseOptions noIncludes = ConfigParseOptions.defaults().setIncluder(new ConfigIncluder() {
      public ConfigIncluder withFallback(ConfigIncluder f) { return this; }
      public ConfigObject include(ConfigIncludeContext c, String what) { return ConfigFactory.empty().root(); }
    });
    String[] networks = args[2].split(",");
    for (int n = 0; n < networks.length; n++) {
      Config preset = ConfigFactory.parseFile(new File(confDir, networks[n] + ".conf"), noIncludes);
      Map<String, String> flat = new TreeMap<>();
      flatten("", preset.root(), flat);
      sb.append("  ").append(q(networks[n])).append(": {");
      int i = 0;
      for (var kv : flat.entrySet()) sb.append(i++ == 0 ? "" : ", ").append(q(kv.getKey())).append(": ").append(q(kv.getValue()));
      sb.append(n + 1 < networks.length ? "},\n" : "}\n");
    }
    // The history-expiry points each chain names (history-cutoffs in conf/base/chains/<network>-chain.conf): the
    // named values fukuii.history.chain accepts on that chain, besides none, pivot and a custom <number>:<hash>.
    sb.append("},\n\"historyPoints\": {\n");
    for (int n = 0; n < networks.length; n++) {
      Config chain = ConfigFactory.parseFile(new File(base, "chains/" + networks[n] + "-chain.conf"), noIncludes);
      List<String> points = chain.hasPath("history-cutoffs") ? new ArrayList<>(chain.getObject("history-cutoffs").keySet()) : new ArrayList<>();
      Collections.sort(points);
      sb.append("  ").append(q(networks[n])).append(": [");
      for (int i = 0; i < points.size(); i++) sb.append(i == 0 ? "" : ", ").append(q(points.get(i)));
      sb.append(n + 1 < networks.length ? "],\n" : "]\n");
    }
    sb.append("},\n\"settings\": [\n");
    for (int i = 0; i < out.size(); i++) {
      Entry e = out.get(i);
      sb.append("  {\"key\":").append(q(e.key))
        .append(",\"file\":").append(q(e.file))
        .append(",\"line\":").append(e.line)
        .append(",\"type\":").append(q(e.type))
        .append(",\"default\":").append(q(e.value))
        .append(",\"doc\":").append(q(e.doc))
        .append(e.env.isEmpty() ? "" : ",\"env\":" + q(e.env)).append("}")
        .append(i + 1 < out.size() ? ",\n" : "\n");
    }
    sb.append("]\n}\n");
    Files.writeString(new File(args[1]).toPath(), sb.toString(), StandardCharsets.UTF_8);
    System.err.println("config-schema: " + out.size() + " settings -> " + args[1]);
  }

  static void flatten(String prefix, ConfigValue v, Map<String, String> into) {
    if (v instanceof ConfigObject obj && !obj.isEmpty()) {
      for (String k : obj.keySet()) flatten(prefix.isEmpty() ? k : prefix + "." + k, obj.get(k), into);
    } else into.put(prefix, v.render(CONCISE));
  }

  static boolean skip(String path) {
    if (!path.startsWith("fukuii.blockchains.")) return false;
    String rest = path.substring("fukuii.blockchains.".length());
    return rest.contains("."); // fukuii.blockchains.<chain>.* : chain parameters
  }

  static void walk(String path, ConfigValue v) {
    if (skip(path)) return;
    if (v instanceof ConfigObject obj && !obj.isEmpty()) {
      List<String> keys = new ArrayList<>(obj.keySet());
      for (String k : keys) walk(path + "." + ConfigUtil.quoteString(k).replaceAll("^\"([A-Za-z0-9_-]+)\"$", "$1"), obj.get(k));
      return;
    }
    ConfigOrigin o = v.origin();
    if (o.filename() == null && raw != null) { }
    String file = o.filename() == null ? "" : new File(o.filename()).getName();
    String rendered;
    try { rendered = v.render(CONCISE); } catch (Exception ex) { rendered = String.valueOf(v.unwrapped()); }
    // The default as written, substitutions kept (resolution would bake in this host's home directory).
    try {
      ConfigValue w = raw.root();
      for (String part : ConfigUtil.splitPath(path)) w = ((ConfigObject) w).get(part);
      String asWritten = w.render(CONCISE);
      if (asWritten.contains("${")) { rendered = asWritten; o = w.origin(); file = o.filename() == null ? file : new File(o.filename()).getName(); }
    } catch (Exception ignored) { }
    String type = switch (v.valueType()) {
      case BOOLEAN -> "boolean";
      case NUMBER -> "number";
      case STRING -> looksDuration(rendered) ? "duration" : looksSize(rendered) ? "size" : "string";
      case LIST -> "list";
      case OBJECT -> "object";
      case NULL -> "null";
    };
    // An include nested in `fukuii { }` relativises its substitutions: ${fukuii.datadir} written in network.conf
    // renders as ${fukuii.fukuii.datadir}, and an environment variable ${?FUKUII_X} as ${?fukuii.FUKUII_X}.
    rendered = rendered.replace("${fukuii.fukuii.", "${fukuii.").replace("${fukuii.user.home}", "${user.home}").replaceAll("\\$\\{\\?fukuii\\.([A-Z0-9_]+)\\}", "\\${?$1}");
    String env = "";
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*),\\$\\{\\?([A-Z0-9_]+)\\}$").matcher(rendered);
    if (m.matches()) { rendered = m.group(1); env = m.group(2); }
    if (rendered.contains("${")) type = "string";
    String doc = String.join("\n", o.comments()).strip();
    out.add(new Entry(path, file, o.lineNumber(), type, rendered, doc, env));
  }

  static boolean looksDuration(String s) {
    return s.replace("\"", "").matches("\\d+(\\.\\d+)?[\\s.]*(ns|us|ms|millis|milliseconds|s|seconds?|m|minutes?|h|hours?|d|days?)");
  }

  static boolean looksSize(String s) {
    return s.replace("\"", "").matches("\\d+(\\.\\d+)?\\s*(B|K|KB|KiB|M|MB|MiB|G|GB|GiB|T|TB|TiB|k|m|g)");
  }

  static String q(String s) {
    StringBuilder b = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
      }
    }
    return b.append('"').toString();
  }
}
