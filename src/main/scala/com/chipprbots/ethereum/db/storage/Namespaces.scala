package com.chipprbots.ethereum.db.storage

object Namespaces:
  val ReceiptsNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('r'.toByte)
  val HeaderNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('h'.toByte)
  val BodyNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('b'.toByte)
  val NodeNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('n'.toByte)
  val CodeNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('c'.toByte)
  val ChainWeightNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('w'.toByte)
  val AppStateNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('s'.toByte)
  val KnownNodesNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('k'.toByte)
  val HeightsNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('i'.toByte)
  val FastSyncStateNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('f'.toByte)
  val TransactionMappingNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('l'.toByte)
  val BlockFirstSeenNamespace: IndexedSeq[Byte] = IndexedSeq[Byte]('m'.toByte)
  val FlatSlotNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('d'.toByte) // Flat storage slot data (Besu: ACCOUNT_STORAGE_STORAGE)
  val FlatAccountNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('a'.toByte) // Flat account data (Besu: ACCOUNT_INFO_STATE, geth 'a' convention)
  val HealingFrontierNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('g'.toByte) // Post-SNAP healing frontier (node hash -> pathset), Layer-2 resume
  val BfsQueueNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('q'.toByte) // BFS level queue (streaming frontier rebuild — OOM-safe at L7+)
  val SnapSyncProgressNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('p'.toByte) // SNAP download progress (stateRoot -> JSON cursors, account + storage)
  val StateTriePathNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('t'.toByte) // state trie nodes, path-keyed (PathScheme only)
  val StorageTriePathNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('u'.toByte) // storage trie nodes, path-keyed, scoped by accountHash (PathScheme only)
  val BlockAccessListNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('j'.toByte) // EIP-7928 block access lists (block hash -> RLP), go-ethereum's `accessListPrefix`
  val StateChangesetNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('v'.toByte) // per-block changeset records of the position-keyed state (spec 018 Track C)
  // 'x' is reserved by spec 025
  val AccountTrieHistoryNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('y'.toByte) // what the rows of `t` held before each block, under archive (spec 018 data-model 15)
  val StorageTrieHistoryNamespace: IndexedSeq[Byte] =
    IndexedSeq[Byte]('z'.toByte) // what the rows of `u` held before each block, under archive (spec 018 data-model 15)

  val nsSeq: Seq[IndexedSeq[Byte]] = Seq(
    ReceiptsNamespace,
    HeaderNamespace,
    BodyNamespace,
    NodeNamespace,
    CodeNamespace,
    ChainWeightNamespace,
    AppStateNamespace,
    KnownNodesNamespace,
    HeightsNamespace,
    FastSyncStateNamespace,
    TransactionMappingNamespace,
    BlockFirstSeenNamespace,
    FlatSlotNamespace,
    FlatAccountNamespace,
    HealingFrontierNamespace,
    BfsQueueNamespace,
    SnapSyncProgressNamespace,
    StateTriePathNamespace,
    StorageTriePathNamespace,
    // Added in 0.9.0. RocksDbDataSource opens with setCreateMissingColumnFamilies(true), so an existing database gains
    // the empty column family on its next start; nothing is migrated.
    BlockAccessListNamespace,
    // Added by spec 018 Track C (C3a), in the same way: an existing database gains the empty column family on its next
    // start. Nothing writes it until the unified state layout commits a block (C3b).
    StateChangesetNamespace,
    // The state history of an archive (B-1149), in the format of 1.0.0 in both pruning modes: empty under `basic`. Added
    // later they would raise the database's format, since an older build does not open a database that has them.
    AccountTrieHistoryNamespace,
    StorageTrieHistoryNamespace
  )
