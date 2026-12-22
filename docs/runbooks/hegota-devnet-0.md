# Running fukuii on hegota-devnet-0

hegota-devnet-0 is a short-lived devnet that ethPandaOps runs for the Hegotá upgrade (Bogotá on the execution layer,
Heze on the consensus layer). It is an Ethereum (ETH) network only; nothing on ETC or Mordor changes. ethPandaOps can
reset it or shut it down without notice, and the next Hegotá devnet will have a new genesis and its own entry. Use it
to test Hegotá, not to keep anything.

This branch, `hegota-devnet-1`, runs the next devnet's rules (tests-hegota-devnet@v1.0.0): a node built from it does not
follow hegota-devnet-0 past Bogotá: the first block that meets a changed rule (a frame transaction, or `0xff` in any
transaction) can split it off. Use a build of the `hegota-devnet-0` branch.

fukuii has it built in: no genesis file or chain config to fetch for the execution client. The consensus client still
needs the devnet's published network configuration.

Shape of the chain (ethpandaops/hegota-devnets `network-configs/devnet-0/metadata/genesis.json`, checked against the
live network on 2026-12-14):

- chain id and network id 705632405 (`0x2a0f1895`)
- genesis 2026-12-14 11:19:00 UTC (timestamp 1797247140), hash
  `0x5007c225d6a8656c8d3e01ec3cfa9823490b8df1f5e3835999162d7bfc48a758`
- proof of stake from genesis (TTD 0); every fork through Osaka, BPO1, BPO2 and Amsterdam is active at genesis
- **Bogotá at 1797254880** (2026-12-14 13:28:00 UTC). Fork id `0x155f9ff5` before it and `0x055bc917` after it.
- deposit contract `0x00000000219ab540356cBB839Cbe05303d7705Fa`

## 1. Launch the execution client

```bash
fukuii hegota-devnet-0
```

Or with the jar, `-D` options before `-jar`:

```bash
java -Xmx4g -Dfukuii.datadir=/data/hegota-devnet-0 -jar fukuii-assembly-<version>.jar hegota-devnet-0
```

Without `-Dfukuii.datadir` the datadir is `~/.fukuii/hegota-devnet-0`. This loads `conf/hegota-devnet-0.conf`, which
is the same profile as Platåberget's:

- `storage-scheme = "path"`;
- eth/70 and eth/71 offered. eth/72 stays off: the devnet's clients disagree on the form of type-6 (frame)
  transactions there;
- `network.engine-api.enabled = true`, on `localhost:8551`.

From the chain entry: `do-snap-sync = false` (blocks come from the consensus client) and
`mining.protocol = "engine-api"`. Peers come from the devnet's published execution-layer bootnodes
(`metadata/enodes.txt`); there is no DNS tree.

At first start fukuii writes the Engine API secret to `<datadir>/jwt.hex` (see [Hoodi](hoodi.md#2-the-engine-api) for
the rules on the secret file).

## 2. Pair a consensus client

The consensus client needs a Hegotá build and the devnet's testnet directory. Clone
[ethpandaops/hegota-devnets](https://github.com/ethpandaops/hegota-devnets) and use
`network-configs/devnet-0/metadata` (it holds `config.yaml`, `genesis.ssz` and `bootstrap_nodes.txt`). With
Lighthouse's devnet image, `ethpandaops/lighthouse:hegota-devnet-0`:

```bash
METADATA=/path/to/hegota-devnets/network-configs/devnet-0/metadata

docker run --rm --network host \
  -v "$METADATA":/network:ro \
  -v /data/lighthouse-hegota:/data \
  -v ~/.fukuii/hegota-devnet-0/jwt.hex:/jwt.hex:ro \
  ethpandaops/lighthouse:hegota-devnet-0 lighthouse bn \
    --testnet-dir /network --datadir /data \
    --execution-endpoint http://127.0.0.1:8551 --execution-jwt /jwt.hex \
    --allow-insecure-genesis-sync \
    --boot-nodes "$(grep -v '^#' "$METADATA/bootstrap_nodes.txt" | sed '/^$/d' | paste -sd,)"
```

`--allow-insecure-genesis-sync` lets Lighthouse sync from the devnet's genesis, which on a young devnet takes minutes.
Other consensus clients work the same way with their own `hegota-devnet-0` image and the same testnet directory.
Without a consensus client the execution client does not reach the head.

## 3. Check it

- `eth_chainId` returns `0x2a0f1895`; `net_version` returns `705632405`.
- Block 0's hash is the one above (`eth_getBlockByNumber` with `0x0`).
- `eth_config` reports `current.forkId` `0x055bc917` once the head is past Bogotá.
- The devnet's own pages: <https://hegota-devnet-0.ethpandaops.io/>.

## When the devnet is reset or ends

A reset means a new genesis: this entry no longer matches it, and the node finds no peers that share its fork id.
Stop the node, and run the next devnet when fukuii ships it, or as an operator chain entry
(`fukuii.blockchains.custom-chains-dir`, [Node Configuration](node-configuration.md)) under a key of its own: an
operator entry may not reuse the built-in key `hegota-devnet-0`.
