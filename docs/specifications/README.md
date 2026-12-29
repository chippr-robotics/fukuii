# Technical Specifications

This directory contains technical specifications and protocol documentation for Fukuii.

## Contents

### Encoding Specifications
- **[RLP Integer Encoding Specification](RLP_INTEGER_ENCODING_SPEC.md)** - Recursive Length Prefix integer encoding specification

### EVM Compatibility
- **[Ethereum Mainnet EVM Compatibility](ETHEREUM_MAINNET_EVM_COMPATIBILITY.md)** - Comprehensive analysis of EIPs, VM opcodes, and protocol features required for full Ethereum mainnet execution client compatibility

### Hard Forks
- **[Glamsterdam (Amsterdam + Gloas)](GLAMSTERDAM.md)** - EIP-7773 scope, activation schedule (Platåberget, Sepolia), Engine API and networking changes, fukuii implementation status, and how to test against the Platåberget testnet
- **[Frame transactions (EIP-8141)](FRAME-TRANSACTIONS.md)** - the pinned EIP-8141 revision, fixtures and devnet, and the conformance matrix: each EIP section with its fukuii file, its test or vector, and its status
- **[Elysium (ML-DSA precompiles, EIP-8355)](ELYSIUM-MLDSA.md)** - the draft ETC fork's three verification precompiles: addresses, input, gas, activation and what other clients support

## Related Documentation

- [ADRs](../adr/README.md) - Architecture Decision Records
- [VM ADRs](../adr/vm/README.md) - EVM-specific implementation decisions
- [Consensus ADRs](../adr/consensus/README.md) - Consensus and protocol decisions

## See Also

For Ethereum Improvement Proposal (EIP) implementations, see:
- [VM ADRs](../adr/vm/README.md) - EIP implementation decisions
- [Consensus ADRs](../adr/consensus/README.md) - Protocol-level specifications
