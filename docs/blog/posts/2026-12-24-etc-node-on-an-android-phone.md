---
date: 2026-12-24
authors:
  - chippr
categories:
  - Guides
slug: etc-node-on-an-android-phone
description: How to run a fukuii Ethereum Classic node on an Android phone with 5.5 GB of RAM, with the exact JVM and RocksDB settings, the measured memory use, and the problems we hit on the way to the chain head.
---

# Run an Ethereum Classic node on an Android phone

A fukuii node can sync Ethereum Classic (ETC) on an Android phone. Ours has 5.5 GB of RAM and 8 ARM cores, and it
reached the head of the chain. The default settings are too large for a phone, so this guide gives the settings that
worked, the reasons for them, and what they cost in time.

<!-- more -->

This is one phone and one sync. Treat it as an experiment to repeat. It is not a supported production setup.

## What you need

- **A 64-bit ARM Android phone.** We used one with 5.5 GB of RAM.
- **[UserLAnd](https://github.com/CypherpunkArmory/UserLAnd)**, an app that runs a Linux distribution without rooting
  the phone. We used Ubuntu 26.04.
- **Free storage.** Our database is 42 GB. Read [the storage section](#watch-the-storage) before you start.
- **Power and Wi-Fi.** The sync takes days.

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
    account-concurrency = 8             # default 16
    storage-concurrency = 8             # default 16
    healing-concurrency = 8             # default 16
    healing-visited-cap = 1000000       # default 4000000
    healing-traversal-parallelism = 1   # default 4
  }
}
```

The `history.chain` line saves storage, not memory. It needs fukuii 0.16.0 or later, and it cannot be undone without a
new sync. Read [the storage section](#watch-the-storage) before you use it.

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

| Stage | Time | Peak resident memory |
|-------|------|----------------------|
| Download the state (86 million accounts) | 57 h 40 min | 1.6 GiB |
| Check the state after a restart (171 million trie nodes) | 49 h 20 min | 1.5 GiB |
| Import blocks up to the chain head | 1 h 13 min | 1.3 GiB |

From the start of the successful state download to the chain head took a little over six days. For about 35 hours of
that, the node was not running. The sync ran on fukuii 0.15.0. The same database has since run on 0.16.0, which followed
the head with a peak of 1.2 GiB in a short run of 24 minutes.

Resident memory does not include pages that Android has moved to swap, so the real footprint can be larger.

## The restart that cost two days

After the download, a snap sync "heals" the state: it finds and fetches the pieces that changed in the meantime. Our
node stopped during that phase. On the next start, it had to walk the whole state to find out what was missing.

With the default healing settings, that walk filled the 1.25 GiB heap in about three minutes and the node ran out of
memory. A heap dump showed 3.85 million entries in the set of visited nodes, and four large chunks of the trie in
memory at once. The last two settings in the configuration fix this. They keep a smaller set and process one chunk at
a time.

The walk then finished within the heap. It took two days and found nothing missing. **If you can, do not stop the node
between the end of the state download and the end of healing.**

## Watch the storage

By default, reaching the head is not the end of the download. The node then fetches the body and receipts of every old
block in the background. Ours had fetched about 2 million of 26 million blocks, its database was 42 GB, and the phone
had 22 GB free. The early blocks are small, so we did not expect the rest to fit.

The setting `history.chain = "pivot"` avoids this. The pivot is the block whose state the snap sync downloaded. With
this setting, the node keeps all block headers, the current state, and every full block after the pivot. It does not
fetch older bodies and receipts.

We added the setting after our sync, on fukuii 0.16.0, and restarted the node:

- It did not need a new sync, and it was at the head again in about two and a half minutes.
- The download of old blocks did not resume.
- A request for block 1,000,000 now returns the error `4444 pruned history unavailable`.

You can set it before the first sync too. The
[history expiry guide](../../operations/history-expiry.md) recommends it for small devices, but we have not tested a new
sync with it on the phone.

Know the cost before you turn it on:

- **It is one-way.** On ETC, the only way to get the old history back is to sync again.
- **It deletes old blocks that you already have.** A background task removes them. The space does not come back at once.
  The task finishes only when the head is 90,000 blocks past the pivot, which is about two weeks of ETC blocks.
- **Old lookups stop working.** Blocks, receipts and logs from before the pivot are not available. Current balances are
  not affected.
- **The node cannot help others to sync from genesis.** Do not use this setting on a node that serves as an archive.

To confirm the setting, call `eth_capabilities` in the same way as `eth_syncing` above. The `oldestBlock` value under
`blocks` is the first block that the node keeps.

Do not use `chain-download-enabled = false` for this purpose. In 0.16.0, a node that has already synced resumes the old
download without reading that setting.

The database still grows with each new block. Check the free space often with `df -h ~`, and stop the node before the
phone is full. The [disk management runbook](../../runbooks/disk-management.md) covers the other options.

## Is it useful?

It is a real node. It checks each new block itself, and it answers RPC requests on the phone. By default, the RPC
port listens only on `127.0.0.1`. Other apps on the same phone can still reach that address, so do not keep a funded
account in this node.

It is also slow to sync, and Android can end it at any time. Do not depend on it for mining or for a service. For that,
start with the [first start runbook](../../runbooks/first-start.md) on a larger machine.

If you try this on another phone, please open an
[issue](https://github.com/chippr-robotics/fukuii/issues) with the model, its RAM, and the peak from your
`monitor.log`.
