package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

/** A node hash as the key of a map on the block-import path (B-1077).
  *
  * Pekko's `ByteString` hashes and compares as a `Seq[Byte]`: `hashCode` runs `MurmurHash3.seqHash` over the boxed
  * bytes (`Statics.anyHash` per byte) on every call, and `equals` runs `sameElements` (`BoxesRunTime.equals` per
  * byte). Keyed on it, each map operation of a 32-byte hash pays both. This key hashes the bytes once, with
  * `java.util.Arrays.hashCode`, and compares them with `java.util.Arrays.equals`, as `DecodedNodeCache.Key` does.
  *
  * `bytes` is the hash's backing array when it is a whole compact `ByteString` (`toArrayUnsafe`), a copy otherwise;
  * it is read, never written.
  */
final private[storage] class NodeKey(val hash: ByteString):
  private val bytes: Array[Byte] = hash.toArrayUnsafe()
  private val hashed: Int = java.util.Arrays.hashCode(bytes)

  override def hashCode: Int = hashed

  override def equals(that: Any): Boolean =
    that match // java.lang.Object.equals signature is fixed by the JVM
      case k: NodeKey => (k eq this) || (k.hashed == hashed && java.util.Arrays.equals(k.bytes, bytes))
      case _          => false

  override def toString: String = s"NodeKey($hash)"
