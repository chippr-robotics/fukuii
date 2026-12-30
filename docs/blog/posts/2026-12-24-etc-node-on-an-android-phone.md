---
date:
  created: 2026-12-24
  updated: 2026-12-29
authors:
  - chippr
categories:
  - Guides
slug: etc-node-on-an-android-phone
description: How to run a fukuii Ethereum Classic node on an Android phone with 5.5 GB of RAM, with the exact settings, and a measured fresh sync on fukuii 1.0.0 in 4 hours and 19 minutes.
---

# Run an Ethereum Classic node on an Android phone

A fukuii node can sync Ethereum Classic (ETC) on an Android phone. Ours has 5.5 GB of RAM and 8 ARM cores, and it
synced from an empty database to the head of the chain in 4 hours and 19 minutes on fukuii 1.0.0. The default settings
are too large for a phone, so this guide gives the settings that worked and the reasons for them.

<!-- more -->

This is one phone, with one sync on each of two versions. Treat it as an experiment to repeat. It is not a supported
production setup.

!!! note "Updated 2026-12-29 for fukuii 1.0.0"
    The first version of this post described a sync on 0.15.0 that took about six days. We deleted that database and
    synced again on 1.0.0. The settings are the same, with one addition: `pow-snap-peer-wait`.

## What you need

- **A 64-bit ARM Android phone.** We used one with 5.5 GB of RAM.
- **[UserLAnd](https://github.com/CypherpunkArmory/UserLAnd)**, an app that runs a Linux distribution without rooting
  the phone. We used Ubuntu 26.04.
- **Free storage.** Our database is 19 GB after the sync, and it grows. Read
  [the storage section](#watch-the-storage) before you start.
- **Power and Wi-Fi.** Our sync took one night. Yours can take longer if peers are hard to find.

## Why the defaults do not fit

The package starts the Java virtual machine (JVM) with a 3 GB heap. RocksDB, the database, adds two 512 MB memory
budgets outside that heap. Android also needs memory for itself and for its apps.

When memory runs short, Android kills processes. It does not ask the node to stop, so the node log simply ends.
On our phone it took down the whole UserLAnd session. An early attempt with 128 MiB database caches reached about
2.4 GB of resident memory before that happened.

The goal is therefore to keep the whole process small. The Java heap is only one part of it.

## Step 1: install fukuii

Inside the UserLAnd Ubuntu session:

```bash
sudo add-apt-repository ppa:chipprbots/fukuii
sudo apt update
sudo apt install fukuii tmux procps
```

The package also installs the Java runtime.

Check the version with `dpkg -l fukuii`. This guide needs 1.0.0 or later. If the PPA still gives you an older version,
download `fukuii_1.0.0_all.deb` from the [release page](https://github.com/chippr-robotics/fukuii/releases/tag/v1.0.0)
and install it with `sudo apt install ./fukuii_1.0.0_all.deb`.

If you already run an older version, 1.0.0 refuses its database and you must sync again. The
[1.0.0 post](2026-12-28-fukuii-1-0-0.md) explains why.

## Step 2: write the low-memory configuration

Save this as `~/.fukuii/etc-lowmem.conf`. Run `mkdir -p ~/.fukuii` first if the directory does not exist.

```hocon
include file("/etc/fukuii/etc.conf")

fukuii {
  history.chain = "pivot"               # do not download old blocks (default "none": keep everything)
  db.rocksdb {
    block-cache-size = 67108864         # 64 MiB (default 512 MiB)
    db-write-buffer-size = 67108864     # 64 MiB (default 512 MiB)
    max-total-wal-size = 67108864       # on disk, not in memory
    partition-index-and-filters = true  # lets the cache evict index and filter blocks
    max-open-files = 256                # default 512
    max-threads = 2                     # default 4
  }
  network {
    # The node could not bind the IPv6 address "::" under UserLAnd, so use IPv4.
    server-address.interface = "0.0.0.0"
    discovery.interface = "0.0.0.0"
    automatic-port-forwarding = false
    peer {
      max-outgoing-peers = 15           # default 50
      max-incoming-peers = 5            # default 30
    }
  }
  sync.snap-sync {
    pow-snap-peer-wait = 24 hours       # default 10 minutes
    account-concurrency = 8             # default 16
    storage-concurrency = 8             # default 16
    healing-concurrency = 8             # default 16
    healing-visited-cap = 1000000       # default 4000000
    healing-traversal-parallelism = 1   # default 4
  }
}
```

The `history.chain` line saves storage, not memory. It cannot be undone without a new sync. Read
[the storage section](#watch-the-storage) before you use it.

The `pow-snap-peer-wait` line matters on the first start. A new node waits for two peers that can serve a snap sync. If
it finds none within 10 minutes, it gives up on snap sync and imports every block from genesis, which is not practical
on a phone. Our node needed about 21 minutes to find its first peers, so we made the wait longer.

The IPv4 lines are not about memory either. Without them the node failed with `UnsupportedAddressTypeException`.

## Step 3: write the launcher

Save this as `~/.fukuii/etc-lowmem.sh`:

```bash
#!/bin/bash
# Start fukuii on ETC with a small memory footprint.
export MALLOC_ARENA_MAX=2
exec /usr/bin/fukuii \
  -J-Xms512m -J-Xmx1280m -J-Xss512k \
  -J-XX:MaxDirectMemorySize=192m \
  -J-XX:MaxMetaspaceSize=192m \
  -J-XX:ReservedCodeCacheSize=96m \
  -J-XX:ParallelGCThreads=2 -J-XX:ConcGCThreads=1 -J-XX:CICompilerCount=2 \
  -J-XX:G1PeriodicGCInterval=60000 \
  -J-XX:HeapDumpPath="$HOME/.fukuii" \
  -Dconfig.file="$HOME/.fukuii/etc-lowmem.conf" \
  "$@"
```

Each group has a purpose:

- **`-Xmx1280m`** caps the Java heap at 1.25 GiB.
- **The direct memory, metaspace and code cache limits** cap the memory that the JVM uses outside the heap.
- **`MALLOC_ARENA_MAX=2`** limits the number of memory pools that the C library creates. With many threads and a
  native database, those pools can waste a lot of memory.
- **The thread limits** reduce memory use and CPU load on an 8-core phone.
- **`G1PeriodicGCInterval`** lets an idle node collect garbage and return memory to the system.

!!! warning "Do not add `etc` to this command"
    With a network argument, fukuii loads that network's own file and ignores `-Dconfig.file`. Your low-memory settings
    are then dropped. The network is already set by the `include` line. See
    [custom configuration files](../../runbooks/node-configuration.md#custom-configuration-files).

## Step 4: record memory while it runs

A killed process cannot log its own death, so we record memory from outside. Save this as `~/.fukuii/run-etc.sh`:

```bash
#!/bin/bash
# Run the node without the terminal UI. Record memory every 15 seconds, then the exit status.
cd "$HOME/.fukuii" || exit 1
MON=monitor.log
echo "=== start $(date) ===" >> "$MON"
[ -f stdout.log ] && mv -f stdout.log stdout.prev.log
./etc-lowmem.sh "$@" > stdout.log 2>&1 &
PID=$!
while kill -0 "$PID" 2>/dev/null; do
  J=$(pgrep -f com.chipprbots.ethereum.App | head -1)
  RSS=$([ -n "$J" ] && awk '/VmRSS/{print $2}' "/proc/$J/status" 2>/dev/null)
  AVAIL=$(awk '/MemAvailable/{print $2}' /proc/meminfo)
  echo "$(date +%T) java_rss_kb=${RSS:-?} memavail_kb=$AVAIL" >> "$MON"
  sleep 15
done
wait "$PID"
STATUS=$?   # save it now: $(date) on the next line would reset $? to 0
echo "=== exit $(date) status=$STATUS ===" >> "$MON"
```

Reading `monitor.log` is simple. A `start` line with no matching `exit` line means that something killed the whole
session. A non-zero status means that the node itself failed, and `stdout.log` says why.

Our first version of this script read `$?` after calling `date`. It recorded `status=0` for every run, including one
that had crashed. The version above has the fix.

## Step 5: start it

```bash
chmod +x ~/.fukuii/etc-lowmem.sh ~/.fukuii/run-etc.sh
tmux new -s fukuii ~/.fukuii/run-etc.sh
```

Detach with `Ctrl-b`, then `d`. The node keeps running when you close the terminal window, as long as Android leaves
UserLAnd alive. Keep the phone on its charger and exempt UserLAnd from battery optimisation.

To use the terminal dashboard instead, run `~/.fukuii/etc-lowmem.sh --tui` inside tmux. Run only one node at a time,
because two nodes cannot share a database.

To stop the node, press `q` in the dashboard, or run `pkill -TERM -f com.chipprbots.ethereum.App`. Give it time to
close the database.

To check progress, ask the node over its local RPC port:

```bash
curl -s -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"eth_syncing","params":[]}' \
  http://127.0.0.1:8546
```

## What we measured

This is the fresh sync on 1.0.0, from an empty database:

| Stage | Time |
|-------|------|
| Find two snap peers (not counted below) | 21 min 34 s |
| Download the state (86 million accounts) | 2 h 47 min |
| Heal the state | 31 s |
| Finish the download of block headers | 1 h 29 min |
| Import blocks up to the chain head | 2 min 27 s |
| **Snap sync start to chain head** | **4 h 19 min** |

The wait for peers includes one restart, which we made to change the peer wait setting. Most peers that answered had no
free place for us.

- **Memory:** resident memory peaked at 1.70 GiB, during the state download. The lowest available memory on the phone
  was 0.96 GiB. A phone with less RAM may not manage this sync.
- **Storage:** the database was 19 GB at the end. The node wrote about 200 GB to reach that point, so do not repeat the
  sync often on a phone.
- **Result:** we compared a block near the head with two public ETC nodes. The block hash and the state root were equal.

Resident memory does not include pages that Android has moved to swap, so the real footprint can be larger.

### Compared with 0.15.0

Our first sync ran on 0.15.0, on the same phone, with almost the same settings:

| | 0.15.0 | 1.0.0 |
|---|--------|-------|
| Download the state | 57 h 40 min | 2 h 47 min |
| Heal or check the state | 49 h 20 min, after a restart | 31 s |
| Peak resident memory | 1.59 GiB | 1.70 GiB |

The state download is the fairest comparison: it was about 21 times faster. Do not compare the total times. The first
sync took about six days, but the node was stopped for about 35 hours of them, and a restart added the long check. These
are single runs, and the peers were different.

At the head, a node needs less. On 0.16.0, ours ran for four days without a restart and peaked at 1.04 GiB.

## Do not stop the node during the first sync

After the download, a snap sync "heals" the state: it finds and fetches the pieces that changed in the meantime. On
0.15.0, our node stopped during that phase. On the next start, it had to walk the whole state to find out what was
missing.

With the default healing settings, that walk filled the 1.25 GiB heap in about three minutes and the node ran out of
memory. The last two settings in the configuration fixed this. They keep a smaller set of visited nodes in memory and
process one chunk of the state at a time. The walk then took two days and found nothing missing.

On 1.0.0 the healing phase was so short that we did not meet this problem. We have not tested a restart in the middle of
a 1.0.0 sync, so we keep the two settings. If you can, let the first sync finish without a stop.

## Watch the storage

By default, reaching the head is not the end of the download. The node then fetches the body and receipts of every old
block in the background. On our first sync it had fetched about 2 million of 26 million blocks, the database was about
41 GB, and the phone had 22 GB free. The early blocks are small, so we did not expect the rest to fit.

The setting `history.chain = "pivot"` avoids this. The pivot is the block whose state the snap sync downloaded. With
this setting, the node keeps all block headers, the current state, and every full block after the pivot. It does not
fetch older bodies and receipts.

We used it for the whole 1.0.0 sync, and the node fetched no old blocks. Earlier, we also added it to a node that had
already synced on 0.16.0. That worked without a new sync.

Know the cost before you turn it on:

- **It is one-way.** On ETC, the only way to get the old history back is to sync again.
- **On a node that has already synced, it deletes the old blocks that you have.** A background task removes them.
  The space does not come back at once. The task finishes only when the head is 90,000 blocks past the pivot, which is
  about two weeks of ETC blocks.
- **Old lookups stop working.** Blocks, receipts and logs from before the pivot are not available. Current balances are
  not affected.
- **The node cannot help others to sync from genesis.** Do not use this setting on a node that serves as an archive.

To confirm the setting, call `eth_capabilities` in the same way as `eth_syncing` above. The `oldestBlock` value under
`blocks` is the first block that the node keeps.

Do not use `chain-download-enabled = false` for this purpose. A node that has already synced resumes the old download
without reading that setting.

The database still grows with each new block. Check the free space often with `df -h ~`, and stop the node before the
phone is full. The [disk management runbook](../../runbooks/disk-management.md) covers the other options.

## Is it useful?

It is a real node. It checks each new block itself, and it answers RPC requests on the phone. By default, the RPC
port listens only on `127.0.0.1`. Other apps on the same phone can still reach that address, so do not keep a funded
account in this node.

Android can still end it at any time. Do not depend on it for mining or for a service. For that,
start with the [first start runbook](../../runbooks/first-start.md) on a larger machine.

If you try this on another phone, please open an
[issue](https://github.com/chippr-robotics/fukuii/issues) with the model, its RAM, and the peak from your
`monitor.log`.
