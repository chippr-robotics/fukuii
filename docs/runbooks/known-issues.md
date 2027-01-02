# Known Issues and Solutions

**Audience**: Operators troubleshooting common problems  
**Last Updated**: 2027-01-02  
**Status**: Living Document

## Overview

This document provides practical solutions for common operational scenarios with Fukuii. Each issue includes symptoms, causes, and step-by-step resolution guides. Most issues have straightforward solutions that can be applied quickly.

## Table of Contents

1. [RocksDB Operations](#rocksdb-operations)
   - [Issue 1: Database Recovery After Unclean Shutdown](#issue-1-database-recovery-after-unclean-shutdown)
   - [Issue 19: The Node Refuses to Start, or Stops](#issue-19-the-node-refuses-to-start-or-stops-to-protect-its-data)
2. [Temporary Directory Configuration](#temporary-directory-configuration)
   - [Issue 17: Native secp256k1 Falls Back to the JVM](#issue-17-native-secp256k1-falls-back-to-the-jvm)
3. [JVM Optimization](#jvm-optimization)
   - [Issue 16: JDK 25 C2 ReduceAllocationMerges Workaround](#issue-16-jdk-25-c2-reduceallocationmerges-workaround) ⚠️ Required on JDK 23+
4. [Network Connectivity](#network-connectivity)
   - [Issue 13: Network Sync Zero-Length BigInteger](#issue-13-network-sync-zero-length-biginteger) ✅ Resolved
   - [Issue 14: ETH68 Peer Connections](#issue-14-eth68-peer-connections) ✅ Resolved
   - [Issue 15: ForkId Compatibility](#issue-15-forkid-compatibility) ✅ Resolved

## RocksDB Operations

RocksDB is a robust embedded key-value database used by Fukuii for blockchain data. This section covers common operational scenarios and their solutions.

### Issue 1: Database Recovery After Unclean Shutdown

**Severity**: High  
**Frequency**: Uncommon  
**Impact**: Node fails to start, or starts a few blocks behind

> **Never delete a `LOCK` file or a write-ahead log.**
>
> - The write-ahead log is the numbered `rocksdb/*.log` files. They hold writes that are nowhere else yet. Deleting
>   them loses data and can leave the database inconsistent.
> - `rocksdb/LOCK` is empty and stays on disk after every stop. What locks the database is the running process, not
>   the file: the operating system releases the lock when that process ends, also after a crash. So a "stale lock" does
>   not exist. Deleting the file of a running node lets a second process open the same database and write to it.

The database is one RocksDB in `<datadir>/rocksdb/`. The data directory is `~/.fukuii/<network>/` unless
`fukuii.datadir` or `FUKUII_DATADIR` says otherwise. The examples use `~/.fukuii/etc`.

#### First: stop restarts and save the logs

**Every start of the node empties `logs/fukuii.log` and `logs/milestone.log`**, before it opens the database. So a
start that is then refused, for example because another node holds the lock, has already emptied the log, also the log
of the running node that shares the data directory. The rotated `fukuii.N.log.zip` files are not emptied, but they only
hold what was rolled over when the log reached 10 MB.

Before you start the node again, stop whatever restarts it (`systemctl stop fukuii`, `docker stop -t 180 fukuii`, your
supervisor) and copy the logs:

```bash
cp -a ~/.fukuii/etc/logs ~/fukuii-logs-$(date +%Y%m%d-%H%M%S)
# Docker (also on a stopped container)
docker cp fukuii:/app/data/logs ./fukuii-logs-$(date +%Y%m%d-%H%M%S)
```

#### What repairs itself at the next start

With the logs saved and the [checks below](#check-first) clean, start the node again. At a start:

1. RocksDB replays the write-ahead log up to the first record that does not read back. What comes back is a prefix of
   the writes, in order, and each batch whole or not at all. After a power loss the node may be some blocks behind.
2. A clear of the state that was interrupted is finished (`[STATE-CLEAR]`).
3. The best block and the index of blocks by number are set to the block whose state is on disk (`[STATE-ANCHOR]`).
   Blocks above it stay stored and are executed again.
4. Stored block bodies that are missing or contradict their header are rewritten, or removed and fetched again.

The `[STATE-ANCHOR]` repair lines are WARN and the default logging configuration does not write them, so a start that
repaired something can look like any other.

This replays a log. It does not repair damaged files, and `fukuii` has no command that does.

#### Check first

1. **Is a node still running on this data directory?** This lists the process that holds the lock. Use `sudo` if the
   node runs as another user. No output means nobody on this host holds it (also check containers and other hosts that
   mount the same disk).
   ```bash
   sudo fuser -v ~/.fukuii/etc/rocksdb/LOCK
   # or
   sudo lsof ~/.fukuii/etc/rocksdb/LOCK
   ```
   In Docker the database is `/app/data/rocksdb` and the images have neither `fuser` nor `lsof`. Run the check on the
   host, on the volume's path, and always with `sudo`: without it an empty answer proves nothing.
   ```bash
   data=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{.Source}}{{end}}{{end}}' fukuii)
   sudo fuser -v "${data:?no /app/data mount}/rocksdb/LOCK"
   ```
   If a process is listed, that is your node, or a second one you did not know of. Stop it properly
   (`systemctl stop fukuii`, `docker stop -t 180 fukuii`, or `kill -TERM <pid>`) and wait for it to end. A start
   against a held lock fails with `While lock file: .../LOCK: Resource temporarily unavailable`.
2. **Is the disk full?**
   ```bash
   df -h ~/.fukuii/etc
   df -i ~/.fukuii/etc
   ```
3. **Is the disk failing?**
   ```bash
   sudo dmesg -T | grep -iE 'i/o error|ext4-fs error|xfs.*(error|corrupt)|nvme.*(error|reset)'
   sudo smartctl -a /dev/<device>
   ```
4. **What did the node and RocksDB say?**
   ```bash
   grep -E 'ERROR|Refusing' ~/.fukuii/etc/logs/fukuii.log | tail -n 40
   tail -n 100 ~/.fukuii/etc/rocksdb/LOG    # RocksDB's own text log; not the write-ahead log
   ```

#### Keep before you change anything

With the node stopped:

- the [logs saved above](#first-stop-restarts-and-save-the-logs), and `<datadir>/rocksdb/LOG*`;
- `<datadir>/node.key` and `<datadir>/keystore/`;
- if there is room, a copy of the whole database, on another disk:
  ```bash
  cp -a ~/.fukuii/etc/rocksdb /path/on/another/disk/rocksdb.damaged-$(date +%Y%m%d)
  ```

#### Restore or resync

Resync (or restore a [backup](backup-restore.md)) only when a healthy disk still gives one of these:

- the open fails on a damaged file (messages such as `... may be corrupted`, `checksum mismatch`, `bad magic number`
  or `Corruption:`);
- `[STATE-ANCHOR] The datadir cannot be reconciled at start`;
- a database format or state layout refusal that says the directory is damaged or too old;
- a recorded state fault (`[STATE-MOVE]`) that the node does not clear itself.

**Destructive step.** Move the database aside rather than deleting it, and delete the copy only once the new node is
good (it needs the disk space of both):

```bash
# node stopped, and `fuser` above lists nothing
mv ~/.fukuii/etc/rocksdb ~/.fukuii/etc/rocksdb.bad-$(date +%Y%m%d)
./bin/fukuii etc
```

`node.key` and `keystore/` are beside `rocksdb/`, not in it, and stay. The node syncs from the beginning.

#### Prevention

Stop the node with SIGTERM and give it time to close the database:

```bash
systemctl stop fukuii
# Docker:
docker stop -t 180 fukuii  # the default 10 s is too short
```

Use a UPS on physical servers, watch disk health and free space, and take [backups](backup-restore.md).

---

### Issue 18: 1.0.0 Refuses the Data Directory of an Earlier Release

**Severity**: Expected, once  
**Frequency**: The first start of 1.0.0 on a node that ran an earlier release  
**Impact**: The node exits at start and names the storage layout

1.0.0 needs one resync. It stores the state in a new layout and does not convert the old one, so it refuses an old data
directory and leaves it unchanged: the earlier release still runs on it. Move or delete the `rocksdb` directory inside
the data directory, keep the node key and the keystore, and start again; the node syncs from the beginning. Later
releases upgrade the data directory in place. See the [1.0.0 release notes](../releases/1.0.0.md).

---

### Issue 19: The Node Refuses to Start, or Stops to Protect Its Data

Find your message below. [Save the logs](#first-stop-restarts-and-save-the-logs) before you start the node again: a
start empties them. For all of them: do not delete `LOCK`, `*.log`, `MANIFEST` or `*.sst` files, do not edit the
database with RocksDB tools, and keep the [copies listed above](#keep-before-you-change-anything) before you resync.

#### Refusals at start

| The message says | It means | What to do |
|---|---|---|
| `While lock file: .../LOCK` | Another process holds the database. The stratum event store, `<datadir>/pool-events`, is a second RocksDB with its own lock | Find and stop that process ([check 1](#check-first)) |
| `RocksDB failed to open database at path` or `This data directory cannot be checked`, naming a corrupt file, a checksum or a magic number | A file is damaged | Check the disk, keep a copy, restore or resync |
| `it has column families this build does not know`, or `written by a later version` | A newer release wrote this directory | Start that version or a later one. Do not try to downgrade the directory |
| `This data directory cannot be checked`, otherwise | The read-only look before opening failed; nothing was changed | Fix what the message names (permissions, disk), then start again |
| `database format`, `state layout`, `earlier storage layout` | The directory is from another release or layout, or is damaged | Follow the message. For a pre-1.0.0 directory see [Issue 18](#issue-18-100-refuses-the-data-directory-of-an-earlier-release) |
| `this datadir holds chain`, a fork schedule error, `does not match genesis block` | Wrong data directory or configuration | Use the right directory or configuration. No resync needed |
| `[STATE-ANCHOR] The datadir cannot be reconciled at start` | The block whose state is held, its header or its weight does not fit. Nothing was written | Restore or resync |
| `An offline chain import into this data directory did not finish` | `import` was interrupted | Run the same `import` again. `fukuii.state.import.accept-incomplete = true` starts anyway, at the price the message states |
| `do-snap-sync = false on a node that holds no state` | A SNAP sync cleared the state and did not go on | Set `fukuii.sync.do-snap-sync = true` |
| `clearDoneOnStart=true cannot run` | A property that does not apply to this layout | Remove it |
| Other `Refusing to start:` | A setting, certificate, port or history policy | Fix what the line names. The data is not at fault |

#### `[STORE-FAILED]`: the node stops, exit code non-zero

A write or read of the database failed during an import, or the store stayed busy (at least 5 times over at least 10
minutes with no new head). The line names the RocksDB status (for example `IOError/NoSpace`).

- Do: check free space and the disk, fix the cause, start again.
- Do not: let a service manager restart it in a loop onto a full or failing disk.

#### `Database seems to be in inconsistent state, shutting down`

The consistency check found a block number with no header, and the node shuts itself down. Do not count on the process
ending by itself: check, and stop it if it still runs. Check the disk, keep a copy, restore or resync. The check is
skipped with the Engine API on, and during and after a SNAP sync.

#### `Configuration error`, `Native backend check failed`: exit 1 at start

A setting, or a native library that a configured fork needs, is not usable. The data is not at fault. Fix what the line
names.

#### `... Halting.`: the node halts, exit code 1

Either a native library of a precompile is missing at call time (`... is unavailable at call time`), or an error such as
a stack overflow stopped the runtimes (`Cats Effect shut its runtimes down after a fatal error in a fiber`). The halt
is like `kill -9`; the next start replays the log. Save the logs, fix the installation for a missing library, and report
the second kind with the logs. Delete nothing.

#### `Terminating due to java.lang.OutOfMemoryError`: exit code 3

The JVM ends itself (`-XX:+ExitOnOutOfMemoryError`, set by `bin/fukuii` and the Docker images; a plain `java -jar` has
it only if you pass it). The line is on the console or in the journal, not in `fukuii.log`, and a heap dump may have
been written to `HeapDumpPath`. Give the node more memory, check the free space that the dump took, and start again.

#### `[STATE-MOVE] This node's state takes no further write and is not read`

The node found its own changeset records corrupt (the line before may be `[STATE-RECORDS-CORRUPT]`). The fault is
recorded in the database, so a restart does not lift it; only clearing the state does.

- Do: check the disk. If the node then reports `[STATE-ESCALATION]`, let it clear and sync. Otherwise restore or resync.
- Do not: expect a restart to help.

`[STATE-MOVE] The move from ... was not written` is the same damage met during a move of the head.

#### `[STATE-ESCALATION]`: a node that cannot follow the chain with its state

While it runs regular sync, a `basic` node **clears its state by itself** and syncs it again. Blocks stay. It does this at most once per
`state.recovery.escalation-cooldown` (6 h). An archive does not: see `[STATE-HOLD]`.

- `The state was not cleared`: nothing was given up; the node asks again later.
- `The clear of the state failed. The node stops syncing; restart it.` (also `[STATE-ESCALATION-PIVOT]`, and
  `[STATE-CLEAR] The check before a SNAP sync failed`): restart. The clear is finished at the start.
- `Its state is not given up: the record of its escalations cannot be read`: start once with
  `-Dfukuii.state.recovery.forget-given-up-branches=true`, then remove the flag.

#### `[STATE-ESCALATION-GIVEN-UP]`

The node already gave its state up once for this branch and will not again. It stays on its own chain. Compare its head
with an explorer or another client. If the other chain is right, start **once** with
`-Dfukuii.state.recovery.forget-given-up-branches=true` and remove the flag: left set, the node can clear its state
again and again.

#### During a SNAP sync: `[HANDOFF]`, `[HEAL-COMMIT]`

- `[HANDOFF] ... the sync cannot hand off` or `stopped the hand-off`: the sync restarts itself. Wait.
- `[HANDOFF] ... the store failed under it`, or `[HEAL-COMMIT] Write of ... failed` (after repeated failures healing is
  abandoned): check the disk and free space, then restart. Delete nothing.

#### `[HISTORY-PRUNE]`: pruning of old history stops

The node goes on; only the pruning stops, and the line says why. A failure is retried from what is on disk at the next
start of regular sync. Do not delete history files by hand.

#### `[FENCE] fleet.fenced could not be written back`

A restart would come up unfenced. Fence the node again before you restart it.

#### `[STATE-HOLD]`: an archive stops and waits for you

Head, state and history are kept and served; mining and validator duty stop. With a consensus client, a head the node
cannot follow is answered `SYNCING`, not `VALID` (or error `-38002` where it would reverse the finalized block), so the
consensus client treats the node as still syncing. Follow
[When an archive stops and waits](operating-modes.md#when-an-archive-stops-and-waits). Do not use
`fukuii.state.archive.allow-clear` without a copy of the data directory: it **deletes the history**. A restart changes
nothing.

#### `[STATE-REORG-TOO-DEEP]`

A heavier or named branch leaves the chain below what the node can undo; nothing was moved. The line says what follows.
Compare the head with another source, and see [operating modes](operating-modes.md#when-an-archive-stops-and-waits).

#### `[STATE-CORRUPT]`, `[CORRUPT-NODE]`, `[CORRUPT-CODE]`, `[STATE-REPAIR]`, `[STATE-HISTORY]`

Bytes on disk do not match their hash, or a root in an archive's history is damaged. The node does not use them: it
answers nothing for them, or deletes or overwrites the entry and fetches it from peers.

- Do: treat it as a hardware warning (disk and memory). Watch for repeats.
- Do not: delete database files. For damaged history, restore or resync is the only way to get those blocks' state back.

#### `[STATE-REEXEC-DIVERGED]`

A block this node had accepted fails when executed again: its state or its configuration is not what it was. The block
is not marked invalid. Check for a changed version, fork schedule or configuration, then the disk.

#### `[STATE-FAULT]`, `[LOCAL-STATE-FAULT]`, `[STATE-BUSY]`, `[STATE-HOLE]`

A block was not judged because of this node's own state or a busy store. No peer is blamed and the block is tried
again. One line needs nothing. If they keep coming, check the disk, and look for `[STORE-FAILED]`,
`[STATE-ESCALATION]` or `[STATE-HOLD]`.

#### `[SHUTDOWN] The database did not close cleanly`

The next start replays the log. Start again; delete nothing.

---

### Issue 2: Optimizing RocksDB Performance

**Severity**: Medium  
**Frequency**: Common after months of operation  
**Impact**: Slow block imports, high disk I/O

#### Symptoms

```
WARN  [RocksDbDataSource] - Database operation took 5000ms (expected < 100ms)
INFO  [SyncController] - Block import rate: 5 blocks/second (down from 50+)
```

- Increasing disk usage despite stable blockchain size
- High disk I/O wait times
- Slower RPC queries

#### Root Cause

- **Compaction backlog**: LSM tree needs compaction but hasn't kept up
- **Write amplification**: Multiple rewrites of same data
- **Fragmentation**: SST files not optimally organized
- **Insufficient free space**: < 20% free prevents efficient compaction

#### Workaround

**Step 1: Verify disk space**
```bash
df -h ~/.fukuii/
# Should have > 20% free for optimal RocksDB performance
```

**Step 2: Allow compaction to complete**
```bash
# Check compaction status in logs
grep -i compact ~/.fukuii/etc/logs/fukuii.log | tail -20

# Compaction runs automatically but may take hours
# Monitor with:
watch -n 5 "du -sh ~/.fukuii/etc/rocksdb/*"
```

**Step 3: Force compaction** (if supported)

If Fukuii exposes a compaction trigger (check documentation):
```bash
# Example (may not exist):
# ./bin/fukuii cli compact-database
```

**Step 4: Offline compaction via restart**
```bash
# Stop node during low-traffic period
# RocksDB performs major compaction during startup
# May take 30-60 minutes
./bin/fukuii etc
```

#### Permanent Fix

**Prevention measures**:

1. **Maintain adequate free space** (30%+ recommended):
   ```bash
   # Monitor disk usage
   df -h ~/.fukuii/ | tail -1 | awk '{print $5}' | sed 's/%//'
   # Alert if > 70%
   ```

2. **Use SSD/NVMe storage**:
   - SST file compaction is I/O intensive
   - SSD dramatically improves compaction speed
   - HDD can create compaction backlog

3. **Allocate more resources**:
   - More CPU cores help parallel compaction
   - More RAM caches database operations

4. **Regular maintenance windows**:
   - Restart weekly/monthly during low activity
   - Allows full compaction cycle

5. **Monitor metrics**:
   ```bash
   # If metrics enabled:
   curl http://localhost:9095/metrics | grep rocksdb
   ```

#### Status

**Permanent**: Inherent to LSM tree architecture. Managed through proper resource allocation and maintenance.

---

### Issue 3: File Descriptor Configuration

**Severity**: High  
**Frequency**: Rare  
**Impact**: Node crashes or fails to start

#### Symptoms

```
ERROR [RocksDbDataSource] - Failed to open database
java.io.IOException: Too many open files
```

#### Root Cause

Linux file descriptor limit exceeded. RocksDB opens many SST files simultaneously.

#### Workaround

**Temporary fix** (current session):
```bash
# Increase limit for current session
ulimit -n 65536

# Restart Fukuii
./bin/fukuii etc
```

#### Permanent Fix

**For systemd service**:

Edit `/etc/systemd/system/fukuii.service`:
```ini
[Service]
LimitNOFILE=65536
```

Reload and restart:
```bash
sudo systemctl daemon-reload
sudo systemctl restart fukuii
```

**For user (persistent)**:

Edit `/etc/security/limits.conf`:
```
fukuii_user soft nofile 65536
fukuii_user hard nofile 65536
```

Log out and back in, verify:
```bash
ulimit -n  # Should show 65536
```

**For Docker**:
```bash
docker run -d \
  --ulimit nofile=65536:65536 \
  --name fukuii \
  ghcr.io/chippr-robotics/fukuii:v1.0.0
```

Or in `docker-compose.yml`:
```yaml
services:
  fukuii:
    ulimits:
      nofile:
        soft: 65536
        hard: 65536
```

#### Status

**Fixed**: Set file descriptor limits to 65536 or higher.

---

## Temporary Directory Configuration

Fukuii and its JVM may use temporary directories for various operations. This section covers proper configuration for temp directories.

### Issue 4: Temp Space Configuration

**Severity**: Medium  
**Frequency**: Uncommon  
**Impact**: Node crashes or performance degradation

#### Symptoms

```
ERROR [JVM] - No space left on device: /tmp
WARN  [Fukuii] - Failed to create temporary file
java.io.IOException: No space left on device
```

- Node hangs or crashes unexpectedly
- Slow performance during heavy operations

#### Root Cause

- `/tmp` partition full
- Large temporary files not cleaned up
- Small `/tmp` partition size
- Excessive JVM temporary file usage

#### Workaround

**Immediate fix**:
```bash
# Check temp space
df -h /tmp

# Clean temp files (carefully)
sudo find /tmp -type f -atime +7 -delete  # Files older than 7 days
sudo rm -rf /tmp/hsperfdata_*  # JVM performance data
sudo rm -rf /tmp/java_*  # JVM temporary files
```

#### Permanent Fix

**Option 1: Increase /tmp size**

For tmpfs (RAM-based):
```bash
# Check current size
df -h /tmp

# Increase to 4GB (edit /etc/fstab)
tmpfs /tmp tmpfs defaults,size=4G 0 0

# Remount
sudo mount -o remount /tmp
```

**Option 2: Use dedicated temp directory**

```bash
# Create dedicated temp directory
sudo mkdir -p /var/tmp/fukuii
sudo chown fukuii_user:fukuii_group /var/tmp/fukuii
sudo chmod 700 /var/tmp/fukuii
```

Set in JVM options (`.jvmopts` or startup script):
```
-Djava.io.tmpdir=/var/tmp/fukuii
```

**Option 3: Automated cleanup**

Create systemd timer or cron job:
```bash
#!/bin/bash
# /usr/local/bin/cleanup-fukuii-temp.sh

TEMP_DIR=/var/tmp/fukuii
find "$TEMP_DIR" -type f -mtime +1 -delete  # Delete files older than 1 day
```

Cron:
```cron
0 2 * * * /usr/local/bin/cleanup-fukuii-temp.sh
```

#### Status

**Fixed**: Configure adequate temp space and automated cleanup.

---

### Issue 5: Temp Directory Permissions

**Severity**: Low  
**Frequency**: Rare  
**Impact**: Node fails to start or certain operations fail

#### Symptoms

```
ERROR [JVM] - Permission denied: /tmp/fukuii_xyz
java.io.IOException: Permission denied
```

#### Root Cause

- Temp directory not writable by Fukuii user
- SELinux or AppArmor restrictions
- `/tmp` mounted with `noexec` flag

#### Workaround

```bash
# Fix permissions
sudo chmod 1777 /tmp  # Standard /tmp permissions

# Or for dedicated temp:
sudo chown fukuii_user:fukuii_group /var/tmp/fukuii
sudo chmod 700 /var/tmp/fukuii
```

#### Permanent Fix

**Verify mount options**:
```bash
mount | grep /tmp
# Should NOT have 'noexec' if JVM needs to execute from temp
```

If `/tmp` has `noexec`, use dedicated temp directory (see Issue 4).

**Check SELinux** (if applicable):
```bash
# Check SELinux status
getenforce

# If enforcing, may need context change
# WARNING: Adjust path to match your actual temp directory
sudo semanage fcontext -a -t tmp_t "/var/tmp/fukuii(/.*)?"
sudo restorecon -R /var/tmp/fukuii
```

#### Status

**Fixed**: Ensure proper permissions and mount options.

---

### Issue 17: The Native Crypto Library Falls Back to the JVM

**Severity**: Low (performance only)  
**Frequency**: Hosts with a `noexec` or read-only temp directory, or a platform the jar has no build for  
**Impact**: Public-key recovery (transaction senders, ECRECOVER, EIP-7702 authorities, discv4 and RLPx) runs on
BouncyCastle, about 3x slower per recovery than libsecp256k1, and the BN254 precompiles (ecAdd, ecMul, ecPairing) on
fukuii's JVM code, 15 to 50 times slower. Results are identical: the native library only answers
inputs on which both give the same result, and everything else always runs on the JVM (B-1064).

#### Symptoms

The startup log names the JVM code, with the reason, on a line for each use:

```
INFO  secp256k1 public-key recovery runs on BouncyCastle (CustomNamedCurves secp256k1) (the native library did not load ...)
INFO  BN254 precompiles run on fukuii's JVM code (the native library did not load ...)
```

On a host where it loads you see `... runs on libsecp256k1 (fukuii native library)` and `... run on arkworks (fukuii
native library)`. A build of fukuii without the library for the platform says `no native build for <platform>`.

#### Root Cause

fukuii's native library ships inside its crypto jar and is extracted to `java.io.tmpdir` at startup, then loaded from
there. A `noexec` mount, a read-only root (no writable `/tmp`), or a platform with no build makes the load fail; recovery then stays on the JVM. A native call that throws later also switches the node to the JVM for the
rest of the process, with one WARN naming the cause.

#### Workaround

Give the JVM a writable directory that allows execution, for example:

```bash
mkdir -p /var/lib/fukuii/tmp
JAVA_OPTS="-Djava.io.tmpdir=/var/lib/fukuii/tmp" ./bin/fukuii etc
```

In Kubernetes or Docker with a read-only root, mount a `tmpfs` (without `noexec`) on `/tmp`, or on the directory that
`-Djava.io.tmpdir` names. The BLS12-381 library (`eth_pairings`) is extracted the same way.

`-Dfukuii.secp256k1.backend=jvm` and `-Dfukuii.bn254.backend=jvm` (or `FUKUII_SECP256K1_BACKEND=jvm` and
`FUKUII_BN254_BACKEND=jvm`) turn off each use; with both, the library is never loaded.

---

## JVM Optimization

Fukuii runs on the JVM and benefits from proper tuning for optimal performance. This section covers recommended JVM configurations.

### Debian package: where the JVM flags live

On a `.deb` install the launcher (`/usr/share/fukuii/bin/fukuii`) reads its default JVM
flags (heap, G1, `MaxDirectMemorySize`, OOM-exit and heap-dump) from
`/usr/share/fukuii/conf/application.ini`. That directory is a symlink to `/etc/fukuii`, so
the file you edit is **`/etc/fukuii/application.ini`** (a dpkg conffile: your edits survive
upgrades, dpkg asks before replacing a modified file). Defaults are `-Xmx3g -Xms1g` with the
heap dump written to `/var/lib/fukuii/heapdump.hprof`; the directory must be writable by the
user running the node. Packages before this fix did not install the symlink, so those
installs ran with plain JVM defaults. Precedence (last wins): `application.ini`, then the `JAVA_OPTS`
environment, then flags passed on the command line (`-J-Xmx6g`, `-Dfoo=bar`). In 1.0.0 and before,
`application.ini` won over `JAVA_OPTS`, so `JAVA_OPTS=-Xmx8g` had no effect (B-1293).

### Issue 6: Heap Size Configuration

**Severity**: High  
**Frequency**: Common with default settings  
**Impact**: Node crashes

> Packaged (deb) installs set the heap in `/etc/fukuii/application.ini` (default `-Xmx3g`), not `.jvmopts` — see
> [Debian package: where the JVM flags live](#debian-package-where-the-jvm-flags-live).

#### Symptoms

```
ERROR [JVM] - java.lang.OutOfMemoryError: Java heap space
ERROR [JVM] - java.lang.OutOfMemoryError: Metaspace
ERROR [JVM] - java.lang.OutOfMemoryError: GC overhead limit exceeded
```

Node crashes, especially during:
- Initial sync
- Heavy RPC load
- Large block imports

#### Root Cause

- Heap size too small for workload
- Memory leak (rare)
- Metaspace exhaustion (many classes loaded)

#### Workaround

**Immediate fix**: Restart node (temporary relief)

#### Permanent Fix

**Increase heap size** (`.jvmopts` file):

Default:
```
-Xms1g
-Xmx4g
```

For 16 GB RAM system:
```
-Xms4g
-Xmx8g
-XX:ReservedCodeCacheSize=1024m
-XX:MaxMetaspaceSize=1g
-Xss4M
```

For 32 GB RAM system:
```
-Xms8g
-Xmx16g
-XX:ReservedCodeCacheSize=2048m
-XX:MaxMetaspaceSize=2g
-Xss4M
```

**Guidelines**:
- `-Xms` (initial) = `-Xmx` (max) for predictable behavior
- Heap should be 50-70% of available RAM
- Leave RAM for OS, RocksDB cache, and other processes
- Minimum 4 GB heap recommended
- 8-16 GB ideal for production

**For Docker**:
```bash
docker run -d \
  -e JAVA_OPTS="-Xms8g -Xmx16g" \
  --name fukuii \
  ghcr.io/chippr-robotics/fukuii:v1.0.0
```

**Verify settings**:
```bash
ps aux | grep fukuii | grep -o -- '-Xm[sx][^ ]*'
```

#### Metaspace Issues

If specifically `OutOfMemoryError: Metaspace`:

```
-XX:MaxMetaspaceSize=2g  # Increase from 1g default
```

#### Status

**Fixed**: Configure adequate heap size based on available RAM.

---

### Issue 7: Garbage Collection Tuning

**Severity**: Medium  
**Frequency**: Common with large heaps  
**Impact**: Periodic unresponsiveness, slow sync

#### Symptoms

```
WARN  [GC] - GC pause: 5000ms
INFO  [GC] - Full GC (System.gc()) 8192M->6144M(8192M), 3.5 secs
```

- Periodic freezes (seconds)
- Delayed block imports
- RPC timeouts
- Peer disconnections

#### Root Cause

- Default garbage collector not optimal for large heaps
- Full GC triggered too frequently
- Heap size too small (constant GC pressure)

#### Workaround

Monitor GC activity:
```bash
# Enable GC logging (add to .jvmopts)
-Xlog:gc*:file=/var/log/fukuii-gc.log:time,level,tags
```

#### Permanent Fix

**Use G1GC** (recommended for heaps > 4GB):

Add to `.jvmopts`:
```
-XX:+UseG1GC
-XX:MaxGCPauseMillis=200
-XX:G1HeapRegionSize=32M
-XX:InitiatingHeapOccupancyPercent=45
```

**Or use ZGC** (JDK 25+, for large heaps and low latency):
```
-XX:+UseZGC
-XX:ZCollectionInterval=30
```

**Or use Shenandoah GC** (JDK 25+, alternative low-pause collector):
```
-XX:+UseShenandoahGC
```

**Tuning recommendations**:
- **Heap < 8GB**: Default or G1GC
- **Heap 8-32GB**: G1GC
- **Heap > 32GB**: ZGC or Shenandoah

**Additional tuning**:
```
# Reduce GC frequency by tuning thresholds
-XX:NewRatio=2  # New generation = 1/3 of heap
-XX:SurvivorRatio=8
```

#### Status

**Fixed**: Use appropriate garbage collector and tune parameters.

---

### Issue 8: Production JVM Configuration

**Severity**: Medium  
**Frequency**: Common without tuning  
**Impact**: Suboptimal performance

#### Symptoms

- Slower than expected block imports
- High CPU usage
- Frequent GC pauses
- Poor throughput

#### Root Cause

Default JVM settings not optimized for Fukuii's workload.

#### Permanent Fix

**Recommended production configuration** (`.jvmopts`):

```
# Heap settings (adjust based on available RAM)
-Xms8g
-Xmx8g

# Garbage Collection
-XX:+UseG1GC
-XX:MaxGCPauseMillis=200
-XX:G1HeapRegionSize=32M

# Code cache and metaspace
-XX:ReservedCodeCacheSize=1024m
-XX:MaxMetaspaceSize=1g

# Stack size
-Xss4M

# Performance optimizations
-XX:+UseStringDeduplication
-XX:+OptimizeStringConcat
-XX:+UseCompressedOops

# Required on JDK 23+ (Issue 16). Unlock must precede the diagnostic flag.
-XX:+UnlockDiagnosticVMOptions
-XX:-ReduceAllocationMerges

# Monitoring (optional)
-XX:+PrintFlagsFinal

# GC logging (for troubleshooting)
-Xlog:gc*:file=/var/log/fukuii-gc.log:time,level,tags

# JMX monitoring (optional, for debugging)
# -Dcom.sun.management.jmxremote
# -Dcom.sun.management.jmxremote.port=9999
# -Dcom.sun.management.jmxremote.authenticate=false
# -Dcom.sun.management.jmxremote.ssl=false
```

**For development** (faster compilation, more debugging):
```
-Xms2g
-Xmx4g
-XX:+UseG1GC
-XX:ReservedCodeCacheSize=512m
-XX:MaxMetaspaceSize=512m
```

#### Status

**Fixed**: Use optimized JVM configuration for production.

---

### Issue 9: JVM Version Compatibility

**Severity**: High  
**Frequency**: Rare  
**Impact**: Node fails to start

#### Symptoms

```
ERROR [Fukuii] - Unsupported Java version
ERROR [JVM] - UnsupportedClassVersionError
```

#### Root Cause

- Wrong JVM version (Fukuii requires JDK 25)
- Multiple JVM installations causing confusion

#### Workaround

```bash
# Check current Java version
java -version
# Should show: openjdk version "25.x.x" or similar

# Check which Java is being used
which java
update-alternatives --display java
```

#### Permanent Fix

**Install JDK 25**:
```bash
# Ubuntu/Debian
sudo apt-get update
sudo apt-get install openjdk-25-jdk

# Set as default
sudo update-alternatives --config java
# Select JDK 25

# Verify
java -version
```

**Explicitly set JAVA_HOME** (in startup script or environment):
```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
export PATH=$JAVA_HOME/bin:$PATH
```

**For Docker**: Use official image which includes correct JDK version.

#### Status

**Fixed**: Ensure JDK 25 is installed and used.

---

### Issue 16: JDK 25 C2 ReduceAllocationMerges Workaround

**Severity**: Critical  
**Frequency**: Intermittent, unpredictable  
**Impact**: Silently wrong results, or impossible `NullPointerException`s

#### Symptoms

The node refuses to start (exit status 78) and logs:

```
ERROR [c.c.ethereum.utils.JvmFlagGuard$] - Refusing to start: jdk=25.0.4.1+... runs C2 with ReduceAllocationMerges enabled, ...
```

Fix it by adding the workaround flags (below). Only if you accept the risk — e.g. on a JDK build known to carry the
fix — start anyway with `-Dfukuii.allow-c2-reduce-allocation-merges=true` or
`FUKUII_ALLOW_C2_REDUCE_ALLOCATION_MERGES=true`; the node then starts and logs `Unsafe JVM: ...` as an ERROR.

Without the workaround, the bug itself shows up as an impossible `NullPointerException` (a field that
was just assigned reads back as `null`) or, worse, as a wrong value with no error at all.

#### Root Cause

A HotSpot C2 JIT miscompile, [JDK-8385993](https://bugs.openjdk.org/browse/JDK-8385993) (duplicate
JDK-8393049, which reports silent wrong field values). The `ReduceAllocationMerges` optimisation,
on by default since JDK 23, can mis-read a field through a phi that merges a fresh allocation with an
existing object. It is fixed only in JDK 28. We reproduced it on Temurin 25.0.4.1 and Ubuntu OpenJDK
25.0.4.1 (it crashed scaladoc during `sbt dist`). A consensus client cannot tolerate either outcome.

#### Fix

Start every fukuii JVM on JDK 23 or later with:

```
-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges
```

The order matters: `ReduceAllocationMerges` is a diagnostic flag and is rejected unless
`UnlockDiagnosticVMOptions` comes first.

What already carries it:

| Launch path | Where the flags come from |
|-------------|---------------------------|
| `bin/fukuii` (release zip, `sbt stage`, systemd `ExecStart=.../bin/fukuii`) | `conf/application.ini` |
| Debian package (`/usr/bin/fukuii`) | `debian/fukuii-wrapper.sh` |
| Docker images (`chipprbots/fukuii`, mainnet, mordor, bootnode, distroless, dev, hive) | `ENV JDK_JAVA_OPTIONS` (also covers composes that override the entrypoint to `java`) |
| `ops/start.sh`, `hive/fukuii/fukuii.sh` | explicit flags |
| sbt, and forked test JVMs (IntegrationTest's per-suite forks too, since B-634) | `.jvmopts`, `build.sbt` `Test / javaOptions` |

What does **not**: a hand-written `java -jar fukuii-assembly.jar ...` (shell, systemd, your own
image). Add the flags yourself:

```bash
java -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -jar fukuii-assembly.jar etc
# or, for every java launch in the environment:
export JDK_JAVA_OPTIONS="-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges"
```

On Linux, also add `-XX:TrimNativeHeapInterval=300000`: the JVM then gives memory that native code has freed back to
the system every 5 minutes (B-1291). The images and the launcher set it.

`JDK_JAVA_OPTIONS` makes `java` print `NOTE: Picked up JDK_JAVA_OPTIONS: ...` on stderr; that is
expected. To confirm a running JVM: `jcmd <pid> VM.flags -all | grep ReduceAllocationMerges` should
show `false`, and the startup ERROR above must be absent.

#### Status

**Workaround required** until the runtime JDK carries the JDK-8385993 fix (JDK 28, or a 25.0.x
backport). Then remove the flags everywhere listed above. See
[INF-007](../adr/infrastructure/INF-007-jdk-25-baseline.md).

---

## Network Connectivity

### Issue 10: Network Configuration

**Severity**: Medium  
**Frequency**: Common for new operators  
**Impact**: No peers, no sync

#### Symptoms

```
WARN  [PeerManagerActor] - Disconnected from peer: incompatible network
INFO  [PeerManagerActor] - Active peers: 0
```

All peers disconnect immediately after handshake.

#### Root Cause

Running on wrong network (e.g., trying to connect ETC node to ETH network).

#### Fix

**Verify correct network**:
```bash
# For ETC mainnet:
./bin/fukuii etc

# NOT:
# ./bin/fukuii eth  # This is Ethereum mainnet, not ETC
```

Check logs for network ID:
```bash
grep -i "network\|chain" ~/.fukuii/etc/logs/fukuii.log | head -10
```

#### Status

**User Error**: Ensure correct network specified at startup.

---

### Issue 11: Time Synchronization

**Severity**: Medium  
**Frequency**: Uncommon  
**Impact**: Peer issues, synchronization problems

#### Symptoms

```
WARN  [Discovery] - Message expired or clock skew detected
WARN  [PeerActor] - Peer timestamp out of acceptable range
```

#### Root Cause

System clock significantly different from network time.

#### Fix

**Check time synchronization**:
```bash
timedatectl status
# Should show: "System clock synchronized: yes"
```

**Enable NTP**:
```bash
# Ubuntu/Debian
sudo apt-get install ntp
sudo systemctl enable ntp
sudo systemctl start ntp

# Or use systemd-timesyncd
sudo systemctl enable systemd-timesyncd
sudo systemctl start systemd-timesyncd
```

**Force sync**:
```bash
sudo ntpdate pool.ntp.org
```

#### Status

**Fixed**: Enable and verify NTP time synchronization.

---

### Issue 12: Firewall Configuration

**Severity**: Medium  
**Frequency**: Common in security-hardened environments  
**Impact**: No incoming peers, slow peer discovery

#### Symptoms

```
INFO  [PeerManagerActor] - Active peers: 5 (all outgoing)
WARN  [ServerActor] - No incoming connections
```

#### Root Cause

Firewall blocking required ports (30303/TCP, 30303/UDP).

#### Fix

See [peering.md](peering.md#problem-only-outgoing-peers-no-incoming) and [first-start.md](first-start.md#configure-firewall).

#### Status

**Configuration**: Open required ports in firewall.

---

### Issue 13: Network Sync Zero-Length BigInteger ✅

**Status**: Fixed in v1.0.1

#### Summary

This issue was caused by incorrect handling of empty byte arrays in the RLP serialization layer. The fix ensures empty byte arrays correctly deserialize to zero, per Ethereum specification.

#### Symptoms (for reference)

```
ERROR [o.a.pekko.actor.OneForOneStrategy] - Zero length BigInteger
java.lang.NumberFormatException: Zero length BigInteger
        at java.base/java.math.BigInteger.<init>(BigInteger.java:...)
```

#### Technical Details

- **Location**: `src/main/scala/com/chipprbots/ethereum/domain/package.scala`
- **Affected component**: `ArbitraryIntegerMpt.bigIntSerializer.fromBytes`
- **Root cause**: Did not handle empty byte arrays before calling `BigInt(bytes)`

The fix:
```scala
// Before:
override def fromBytes(bytes: Array[Byte]): BigInt = BigInt(bytes)

// After:
override def fromBytes(bytes: Array[Byte]): BigInt = 
  if (bytes.isEmpty) BigInt(0) else BigInt(bytes)
```

**Test coverage added**: 21+ tests covering all serialization paths.

See commit `afc0626` for full implementation details.

---

### Issue 14: ETH68 Peer Connections ✅

**Status**: Fixed in current release

#### Summary

This issue was caused by incorrect message decoder ordering. Network protocol messages must be decoded before capability-specific messages per the devp2p specification.

#### Symptoms (for reference)

```
DEBUG [c.c.e.n.p2p.MessageDecoder$$anon$1] - Unknown eth/68 message type: 1
INFO  [c.c.e.n.rlpx.RLPxConnectionHandler] - Cannot decode message from <peer-ip>:30303, because of Cannot decode Disconnect
```

#### Technical Details

- **Location**: `src/main/scala/com/chipprbots/ethereum/network/rlpx/RLPxConnectionHandler.scala`
- **Root cause**: ETH68 decoder tried to decode network messages first

The fix:
```scala
// Before:
val md = EthereumMessageDecoder.ethMessageDecoder(negotiated).orElse(NetworkMessageDecoder)

// After:
val md = NetworkMessageDecoder.orElse(EthereumMessageDecoder.ethMessageDecoder(negotiated))
```

See commit `801b236` for full implementation details.

---

## Getting Help

If you encounter an issue not documented here:

1. **Search existing issues**: https://github.com/chippr-robotics/fukuii/issues
2. **Collect information**:
   - Fukuii version
   - Operating system and version
   - JVM version
   - Relevant log excerpts
   - Steps to reproduce
3. **Open new issue**: Provide detailed report with above information

## Contributing to This Document

This is a living document. Your contributions help everyone! If you:
- Find a solution to an issue
- Discover a new operational pattern
- Have improved configurations

Please submit a pull request or open an issue to update this documentation.

---

### Issue 15: ForkId Compatibility ✅

**Status**: Fixed in current release

#### Summary

This issue was caused by incompatible ForkId values being advertised during ETH64+ protocol handshake for nodes starting from low block numbers.

#### Symptoms (for reference)

```
INFO  [c.c.e.n.handshaker.EthNodeStatus64ExchangeState] - STATUS_EXCHANGE: Sending status - bestBlock=1234
INFO  [c.c.e.n.PeerManagerActor] - Handshaked 0/80, pending connection attempts 15
INFO  [c.c.e.b.sync.PivotBlockSelector] - Cannot pick pivot block. Need at least 3 peers, but there are only 0
```

#### Technical Details

- **Location**: `src/main/scala/com/chipprbots/ethereum/network/handshaker/EthNodeStatus64ExchangeState.scala`
- **Root cause**: Bootstrap pivot block only used when `bestBlockNumber == 0`

The fix extends bootstrap pivot usage for ForkId calculation during initial sync:

```scala
// Use bootstrap pivot for ForkId during initial sync
val forkIdBlockNumber = if (bootstrapPivotBlock > 0) {
  val threshold = math.min(bootstrapPivotBlock / 10, BigInt(100000))
  if (bestBlockNumber < (bootstrapPivotBlock - threshold)) bootstrapPivotBlock
  else bestBlockNumber
} else bestBlockNumber
```

**Benefits:**
- Bootstrap pivot used for ForkId calculation during entire initial sync
- Smooth transition from pivot to actual block number when close to synced
- Both regular sync and fast sync (since removed) now maintain stable peer connections

See [CON-006: ForkId Compatibility During Initial Sync](../adr/consensus/CON-006-forkid-compatibility-during-initial-sync.md) for details.

---

**Document Version**: 1.2  
**Last Updated**: 2027-01-02  
**Maintainer**: Chippr Robotics LLC
