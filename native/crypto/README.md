# fukuii-crypto

fukuii's native library, called from the JVM through `java.lang.foreign`. It holds:

- secp256k1 public-key recovery on bitcoin-core's libsecp256k1 (`Secp256k1Backend`, B-1069). In use wherever the jar has
  a build for the platform; BouncyCastle elsewhere, and for inputs the two would treat differently.
- BN254 (EIP-196 and EIP-197) on [arkworks](https://github.com/arkworks-rs/algebra) (`Bn254Backend`, B-872). The three
  precompiles use it wherever the library loads and passes its known answers; the JVM code runs elsewhere, and from the
  first call that fails.

Most clients run gnark or mcl here; arkworks is a separate BN254 implementation,
so a fault in one of those is not also ours. gnark stays the oracle in the tests.

    cargo test --release                      # checks in Rust, about a minute
    cargo build --release                     # target/release/libfukuii_crypto.so
    sbt "testOnly *Bn254NativeDifferentialSpec"   # arkworks, the JVM code and gnark on the same inputs

## Where the JVM finds it

sbt puts this host's `target/release` build into fukuii's jar, and any other platform's from `dist/<os>-<arch>/`
(`linux`, `macos` or `windows`; `x86_64` or `aarch64`). `-Dfukuii.crypto.library=<file>` overrides it. With
`FUKUII_NATIVE_CRYPTO_REQUIRED=1` the tests fail, not skip, when it is missing. Releases carry it for Linux and macOS on x86_64
and aarch64 and for Windows on x86_64 (`.github/workflows/native-crypto.yml`, which the release calls), and `docker/Dockerfile` builds it for the image's
own platform. The Linux builds need glibc 2.35 or later. Elsewhere the JVM code runs. The macOS builds are cross-built on
Linux and checked there; they run on a Mac only when `native-crypto.yml` itself is started by hand. They need macOS 11 or later, as JDK 25 does.

## Rules at the boundary

- A result of 1 to 4 means the precompile rejects the input. Anything else but 0 is a fault in the library: the caller
  runs the JVM code and must not reject the input.
- A panic never crosses into the JVM (`catch_unwind`, `panic = "unwind"`).
- Some faults stop the process, as they would in any native library: an allocation failure, a stack overflow, and
  libsecp256k1's own error callbacks (an internal consistency failure). They never give a wrong result.
- Downcalls are ordinary, not `Linker.Option.critical`: a critical call holds off garbage collection while it runs.
- Memory: a pairing prepares 64 pairs at a time, so an input of any length needs little over 1 MB beside its own bytes.
- Stack: a mul, a recovery and a 300-pair check all ran on a 144 KB thread. The EVM's threads have 16 MiB.
- The portable build uses no ADX or BMI2 code, since arkworks picks that when it is compiled, not when it runs.

## arkworks 0.5.0

Upstream calls arkworks an academic prototype. Two open upstream bugs were traced here: `mul_bits_be` (#1141) is not
used by these functions, and `find_naf` (#1163) runs only on a fixed curve constant in the pairing, never on input. Check
both again, and `Cargo.lock`, before changing the version.

## What else was measured

i5-4430, microseconds for each call, against what the node runs today:

| Function | Today | Native candidate | Decision |
|---|---|---|---|
| BN254 add, against the JVM code | 81 | 5 (arkworks) | in use |
| BN254 mul, against the JVM code | 4,697 | 118 (arkworks) | in use |
| BN254 pairing, 1 pair, against the JVM code | 62,527 | 1,912 (arkworks) | in use |
| BN254 pairing, 5 pairs, against the JVM code | 245,179 | 4,565 (arkworks) | in use |
| Signature recovery, against BouncyCastle | 193 | 59 (libsecp256k1) | in use |
| Signature recovery, against the Besu JNA binding it replaced | 56 | 59 (libsecp256k1) | the same speed; ours can cover Windows and needs no JNA |
| P256VERIFY | 1,150 | 448 (p256) | worth doing next; feature `candidates` |
| Keccak-256, 32 / 136 / 532 bytes | 0.83 / 1.29 / 2.57 | 0.63 / 0.98 / 1.92 (CRYPTOGAMS assembly) | about 25% less; measure in a node first |
| Keccak-256 in plain Rust (`sha3`) | same | same | no |
| MODEXP, 256 and 1,024 bytes | 5,971 / 299,898 | 9,937 / 484,609 (aurora) | no: slower than `BigInteger` |

Signature recovery is timed on the real call path, warmed up; with 4 threads it does about 60,000 a second against
18,000. The Keccak and P256VERIFY candidates were timed with `Linker.Option.critical`; the BN254 calls in the node are not, which
adds a copy and well under a microsecond.
