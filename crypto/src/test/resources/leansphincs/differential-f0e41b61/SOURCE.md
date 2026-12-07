# leanSPHINCS differential corpus (B-740, watchword rule 5)

`corpus.txt` holds the answers of the EthLib reference to 226 random verify cases, plus the keys and signatures they
derive from. `LeanSphincsDifferentialSpec` replays every case through fukuii's `LeanSphincs.verify` and requires the
reference's answer.

## The reference

ethereum/EthLib at f0e41b61ed6349f7ae35e8a4528c7da847bf27a8 (the commit EIP-8141 PR-12714 @ 75fa26cc names for
`LEANSPHINCS_VERIFIER`, and the source of `../ethlib-f0e41b61/`), built with the toolchain in its `lean-toolchain`,
Lean v4.36.0 (`lean-4.36.0-linux.zip` from the leanprover/lean4 release, sha256
`92a996be487b48e1c2f2985be6b150490475c94d02f5a5e26665a9dab780902a`).

The leanSPHINCS modules import no Mathlib, so the generator copies `EthLib/Cryptography/Sphincs/*.lean` and their
transitive imports (`Base/BigEndian`, `Base/Bytes`, `Hash/Keccak`, `HashSig`, `Merkle/Tree`, `Wots`) verbatim into a
scratch Lake package beside `scripts/leansphincs-differential/Main.lean`. That driver calls EthLib's `keyGen`, `sign`,
`verify`, `encodePublicKey`, `encodeSignature`, `decodePublicKey` and `decodeSignature` exactly as EthLib's C export
(`EthLib/Cryptography/Exports/Sphincs.lean`) does. The PyPI wheel `ethlib==0.3.0` is not the reference: it is v0.3.0
(bb6dfe55), whose leanSPHINCS has 16-byte addresses and a different signature layout.

Before generating, the driver reproduced every committed EthLib vector under `../ethlib-f0e41b61/` (2 key_gen, 3 sign,
26 verify).

## Command

```
git init ethlib && git -C ethlib fetch --depth 1 https://github.com/ethereum/EthLib \
    f0e41b61ed6349f7ae35e8a4528c7da847bf27a8 && git -C ethlib checkout FETCH_HEAD
curl -LO https://github.com/leanprover/lean4/releases/download/v4.36.0/lean-4.36.0-linux.zip && unzip lean-4.36.0-linux.zip
mkdir work
python3 -I scripts/leansphincs-differential/gen_corpus.py --ethlib ethlib --lean-bin lean-4.36.0-linux/bin \
    --work work --out crypto/src/test/resources/leansphincs/differential-f0e41b61/corpus.txt
```

Generated 2026-12-07; two runs gave byte-identical output (sha256
`e7430d5764867004b14efa800a77fa5166a2988c6d9c91dec118bc333c1b5f67`). Inputs come from `random.Random(0x81410740)`.

## Cases

8 random keys, each signing 2 random messages (16 reference signatures). For each signature: the valid case, 2 byte
flips at random offsets and one in each region (randomizer, FORS, bottom, middle and top layer), 2 message byte
flips, the key's other message, another key, a byte flip in `PK.seed` and in `PK.root`. Then 2 random 7740-byte
strings. The reference accepts the 16 valid cases and rejects the other 210.

Do not edit the corpus; regenerate it, and on a re-pin replace this directory with the new commit's.
