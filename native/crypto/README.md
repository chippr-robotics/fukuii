# fukuii-crypto

BN254 (EIP-196 and EIP-197) on [arkworks](https://github.com/arkworks-rs/algebra), called from the JVM through
`java.lang.foreign` (`Bn254Native`, B-872). Most clients run gnark or mcl here; arkworks is a separate implementation,
so a fault in one of those is not also ours. gnark stays the oracle in the tests.

**Not wired in.** The precompiles still run the JVM code.

    cargo test --release                      # checks in Rust, about a minute
    cargo build --release                     # target/release/libfukuii_crypto.so
    sbt "testOnly *Bn254NativeDifferentialSpec"   # arkworks, the JVM code and gnark on the same inputs

## Rules at the boundary

- A result of 1 to 4 means the precompile rejects the input. Anything else but 0 is a fault in the library: the caller
  runs the JVM code and must not reject the input.
- A panic never crosses into the JVM (`catch_unwind`, `panic = "unwind"`).
- Downcalls are ordinary, not `Linker.Option.critical`: a critical call holds off garbage collection while it runs.
- The portable build uses no ADX or BMI2 code, since arkworks picks that when it is compiled, not when it runs.

## arkworks 0.5.0

Upstream calls arkworks an academic prototype. Two open upstream bugs were traced here: `mul_bits_be` (#1141) is not
used by these functions, and `find_naf` (#1163) runs only on a fixed curve constant in the pairing, never on input. Check
both again, and `Cargo.lock`, before changing the version.

## What else was measured

i5-4430, microseconds for each call, against what the node runs today:

| Function | Today | Native candidate | Decision |
|---|---|---|---|
| BN254 add | 81 | 5 (arkworks) | this library |
| BN254 mul | 4,697 | 118 (arkworks) | this library |
| BN254 pairing, 1 pair | 62,527 | 1,912 (arkworks) | this library |
| BN254 pairing, 5 pairs | 245,179 | 4,565 (arkworks) | this library |
| ecrecover, default JVM backend | 380 | 63 (libsecp256k1), 313 (k256) | open: B-1069; feature `secp256k1` |
| ecrecover, optional JNA backend | 84 | 63 (libsecp256k1) | as above |
| P256VERIFY | 1,150 | 448 (p256) | worth doing after BN254; feature `candidates` |
| Keccak-256, 32 / 136 / 532 bytes | 0.83 / 1.29 / 2.57 | 0.63 / 0.98 / 1.92 (CRYPTOGAMS assembly) | about 25% less; measure in a node first |
| Keccak-256 in plain Rust (`sha3`) | same | same | no |
| MODEXP, 256 and 1,024 bytes | 5,971 / 299,898 | 9,937 / 484,609 (aurora) | no: slower than `BigInteger` |

The Keccak and ecrecover candidates were timed with `Linker.Option.critical`; the BN254 calls in the node are not, which
adds a copy and well under a microsecond.
