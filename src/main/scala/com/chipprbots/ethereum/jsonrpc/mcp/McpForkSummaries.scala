package com.chipprbots.ethereum.jsonrpc.mcp

/** What each fork the node knows changed, in a line (B-1279), by the name `MilestoneLog.namedMilestones` gives it. For
  * reading only: the rules are in `EvmConfig`, the validators and the chain's configuration.
  */
object McpForkSummaries:

  def of(name: String): Option[String] = Summaries.get(name)

  private val MoreBlobs = "blob parameters only: the blobs a block may carry (EIP-7892)"

  private val Summaries: Map[String, String] = Map(
    "Frontier" -> "the chain's first rules",
    "Homestead" -> "DELEGATECALL (EIP-7), dearer contract creation (EIP-2), new difficulty rule",
    "EIP-106" -> "caps the block gas limit at 2^63 - 1",
    "EIP-150" -> "dearer state-reading opcodes and calls; a call passes on at most 63/64 of the gas",
    "EIP-155" -> "transaction signatures bound to the chain id (replay protection)",
    "EIP-160" -> "dearer EXP opcode",
    "EIP-161" -> "empty accounts are removed from the state",
    "DiffBomb-Pause" -> "pauses the difficulty bomb (ECIP-1010)",
    "DiffBomb-Continue" -> "ends the pause of the difficulty bomb (ECIP-1010)",
    "DiffBomb-Removal" -> "removes the difficulty bomb (ECIP-1041)",
    "Byzantium" -> "REVERT, STATICCALL, RETURNDATA opcodes; MODEXP and bn128 precompiles; status in receipts",
    "Constantinople" -> "bitwise shifts, CREATE2, EXTCODEHASH; net-metered SSTORE (EIP-1283)",
    "Petersburg" -> "Constantinople without EIP-1283",
    "Istanbul" -> "CHAINID, SELFBALANCE, blake2f precompile; cheaper calldata, dearer SLOAD, net-metered SSTORE",
    "Atlantis" -> "Byzantium's opcodes, precompiles and receipt status, and the contract size limit (ECIP-1054)",
    "Agharta" -> "bitwise shifts, CREATE2 and EXTCODEHASH (ECIP-1056)",
    "Phoenix" -> "Istanbul's rules: CHAINID, SELFBALANCE, blake2f, new storage and calldata prices (ECIP-1088)",
    "ECIP-1099" -> "Thanos: Ethash epochs of 60,000 blocks in place of 30,000, which slows the DAG's growth",
    "Muir Glacier" -> "delays the difficulty bomb (EIP-2384)",
    "Magneto" -> "typed transactions, access lists, dearer first access to state, cheaper MODEXP (ECIP-1103)",
    "Berlin" -> "typed transactions, access lists, dearer first access to state, cheaper MODEXP",
    "London" -> "base fee that is burned (EIP-1559), BASEFEE opcode, smaller gas refunds",
    "Mystique" -> "smaller gas refunds (EIP-3529), no new code that starts with 0xEF (EIP-3541) (ECIP-1104)",
    "Spiral" -> "PUSH0, warm coinbase, limited and metered initcode (ECIP-1109)",
    "Wasp" -> ("transient storage, MCOPY, SELFDESTRUCT limits, EIP-1559 transactions with a base fee of 0, set-code " +
      "transactions (EIP-1153, 5656, 6780, 1559, 7702)"),
    "Stinger" -> "calldata floor price (EIP-7623) and a gas cap on each transaction (EIP-7825)",
    "Shanghai" -> "validator withdrawals (EIP-4895), PUSH0, warm coinbase, limited and metered initcode",
    "Cancun" -> "blob transactions (EIP-4844), transient storage, MCOPY, SELFDESTRUCT limits, beacon root in the EVM",
    "Prague" -> ("set-code transactions (EIP-7702), BLS12-381 precompiles, requests to the consensus layer, more " +
      "blobs, calldata floor price"),
    "Osaka" -> ("PeerDAS blobs (EIP-7594), a gas cap on each transaction (EIP-7825), a block size limit, CLZ opcode, " +
      "P-256 precompile, MODEXP limits and prices"),
    "Amsterdam" -> ("block access lists (EIP-7928), new state gas prices (EIP-8037, 8038, 2780), larger contracts, " +
      "transfer logs, SLOTNUM, DUPN, SWAPN and EXCHANGE opcodes"),
    "Bogota" -> ("frame transactions (EIP-8141): steps that check, approve payment and run one by one; an account can " +
      "give up its secp256k1 key for the code it delegates to (EIP-7851) or for another key; ecrecover then no longer " +
      "gives its address, nor that of any account with code of its own, unless the account vouches for the signature " +
      "(EIP-8151) with the new VOUCH opcode (EIP-8565); SELFDESTRUCT sends the balance and deletes nothing (EIP-4758)"),
    "BPO1" -> MoreBlobs,
    "BPO2" -> MoreBlobs,
    "BPO3" -> MoreBlobs,
    "BPO4" -> MoreBlobs,
    "BPO5" -> MoreBlobs
  )
