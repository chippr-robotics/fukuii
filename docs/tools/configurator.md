---
title: Node Configurator
description: Build a Fukuii node configuration file interactively, from an example or from the shipped defaults, and export it.
hide:
  - navigation
  - toc
---

# Node Configurator

Pick an example, adjust what you need, and download a `.conf` file to start your node with. Every setting the node
reads from `conf/base` is here, with its shipped default and the comment that documents it; the file you export holds
only what you changed, on top of the network preset it includes.

<link rel="stylesheet" href="../configurator-app/configurator.css">
<div id="fukuii-configurator" class="fkc" data-schema="../configurator-app/schema.json">
  <noscript>The configurator needs JavaScript. The <a href="../../runbooks/node-configuration/">Node Configuration runbook</a> documents the same settings.</noscript>
  <p class="fkc-loading">Loading the configuration schema…</p>
</div>
<script src="../configurator-app/configurator.js" defer></script>

## How the exported file works

The file starts with `include classpath("conf/<network>.conf")`, the same preset `bin/fukuii <network>` loads, and
then sets only the values you changed. Start the node with the file and **no network argument**:

```bash
bin/fukuii -Dconfig.file=/absolute/path/to/fukuii-node.conf
```

With a network argument (`bin/fukuii mordor -Dconfig.file=…`) the launcher selects that network's own
`conf/<network>.conf` (beside your file, under `conf/` in the working directory, or from the classpath), and your file
is not loaded. The include in the exported file already selects the network.

Values you set on the command line (`-Dfukuii.<key>=<value>`) still win over the file. JVM options, such as the heap
size, are launcher arguments (`-J-Xmx8g`), not configuration keys; the configurator puts them in the start command.

The settings and their defaults are generated from the shipped `src/main/resources/conf/base/*.conf` by
`scripts/docs/config-schema.sh`, and CI fails when they drift. Chain parameter files (fork blocks, genesis,
bootnodes) are consensus data and are not edited here; see [Custom Networks](../runbooks/custom-networks.md).

Related: [Node Configuration runbook](../runbooks/node-configuration.md) ·
[Operating Modes](../runbooks/operating-modes.md) · [Security](../runbooks/security.md) ·
[TLS Operations](../runbooks/tls-operations.md)
