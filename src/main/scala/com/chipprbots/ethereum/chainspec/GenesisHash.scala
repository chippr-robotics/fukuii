package com.chipprbots.ethereum.chainspec

import org.apache.pekko.util.ByteString

import scala.util.Try

import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The hash of a chain's block 0, computed without a node (spec 024 data-model §3): the genesis JSON the config names,
  * read by the loader's own resolution ([[GenesisDataLoader.genesisJson]]), then [[GenesisDataLoader.genesisHeader]],
  * the header the loader stores, over a state root built in a throwaway in-memory trie. Nothing is written anywhere.
  *
  * The registry uses it to check an entry's `genesis-hash` against the genesis it names. `GenesisHashSpec` pins it to
  * the hashes the reference clients publish.
  */
object GenesisHash:

  /** Why a genesis could not be hashed. */
  final case class Failure(stage: String, cause: Throwable):
    def describe: String = s"$stage: ${Option(cause.getMessage).getOrElse(cause.getClass.getSimpleName)}"

  def of(config: BlockchainConfig): Either[Failure, ByteString] =
    for
      json <- GenesisDataLoader.genesisJson(config).toEither.left.map(Failure("not readable", _))
      data <- GenesisDataLoader.parseGenesisData(json).toEither.left.map(Failure("not a genesis file", _))
      header <- Try(GenesisDataLoader.genesisHeader(data)(using config)).toEither.left.map(Failure("refused", _))
    yield header.hash.value

  def render(hash: ByteString): String = hash.toArray.map("%02x".format(_)).mkString("0x", "", "")

  /** A declared `genesis-hash`: `0x` and 64 hex digits, either case. */
  def parse(declared: String): Option[ByteString] =
    Option.when(declared.matches("0[xX][0-9a-fA-F]{64}")) {
      ByteString(declared.drop(2).grouped(2).map(Integer.parseInt(_, 16).toByte).toArray)
    }
