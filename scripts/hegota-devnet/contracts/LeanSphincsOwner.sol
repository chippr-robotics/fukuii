// SPDX-License-Identifier: Apache-2.0
pragma solidity 0.8.28;

/// @title An account owner whose signature is leanSPHINCS, checked through EIP-1271 (B-992).
/// @notice Safe v1.4.1 calls the legacy form `isValidSignature(bytes data, bytes sig)`, magic 0x20c13b0b, with the
/// EIP-712 pre-image as `data`; newer callers use `isValidSignature(bytes32 hash, bytes sig)`, magic 0x1626ba7e. Both
/// are here: the legacy one checks the signature over `keccak256(data)`, which is the hash the Safe signs.
///
/// The signature bytes are `pk (40) || signature (6772)`, and the contract stores `keccak256(pk)`. leanSPHINCS signs 40
/// bytes: here the 32-byte hash and eight zero bytes. That padding is this contract's own rule. EIP-8141 on
/// hegota-devnet-1 has none: there the scheme signs the 40-byte signature hash as it is.
///
/// EIP-8141's protocol verifier cannot be called from here: only a PROOF frame evaluates it, and any other call to its
/// address halts. So verification is EVM code, written definition by definition after ethereum/lean-sphincs
/// `evm/sphincs.py` at commit 27c690a4 (`verify`, `digits`, `fors_pk_from_sig`, `digest`, `position`, `climb`, `adrs`,
/// `th`). Parameters: n 20, hypertree heights 5, 5, 20, FORS k 17 a 10, WOTS w 16 v 40, target sum 375.
///
/// A wrong length, a wrong key or a bad signature answers a non-magic value; nothing reverts, so a Safe reports its
/// own GS024 for every refusal.
contract LeanSphincsOwner {
    bytes4 internal constant MAGIC = 0x1626ba7e;
    bytes4 internal constant LEGACY_MAGIC = 0x20c13b0b;
    bytes4 internal constant REFUSED = 0xffffffff;

    uint256 internal constant PK_LEN = 40;
    uint256 internal constant SIG_LEN = 6772;
    uint256 internal constant N = 20;
    uint256 internal constant FORS_TREES = 17;
    uint256 internal constant FORS_HEIGHT = 10;
    uint256 internal constant OPENING = 220; // (FORS_HEIGHT + 1) * N
    uint256 internal constant CHAINS = 40;
    uint256 internal constant CHAIN_LENGTH = 16;
    uint256 internal constant TARGET_SUM = 375;
    uint256 internal constant WOTS_SIG = 804; // counter (4) + CHAINS * N

    // Address types (`sphincs.py`; 0 to 6 are FIPS 205's).
    uint256 internal constant ADRS_CHAIN = 0;
    uint256 internal constant ADRS_WOTS_PK = 1;
    uint256 internal constant ADRS_TREE = 2;
    uint256 internal constant ADRS_FORS_TREE = 3;
    uint256 internal constant ADRS_FORS_ROOTS = 4;
    uint256 internal constant ADRS_ENCODING = 7;

    /// `0x00 || len(context) || context`: the domain frame the message digest hashes.
    bytes internal constant FRAME = "\x00\x12leanSPHINCS:160-v1";

    /// keccak256 of the owner's leanSPHINCS public key.
    bytes32 public immutable keyHash;

    constructor(bytes32 keyHash_) {
        keyHash = keyHash_;
    }

    function isValidSignature(bytes32 hash, bytes calldata proof) external view returns (bytes4) {
        return verify(keyHash, hash, proof) ? MAGIC : REFUSED;
    }

    function isValidSignature(bytes calldata data, bytes calldata proof) external view returns (bytes4) {
        return verify(keyHash, keccak256(data), proof) ? LEGACY_MAGIC : REFUSED;
    }

    /// `proof` is `pk || signature`, `keccak256(pk) == key`, and the signature verifies over `msg32 || 0x0000000000000000`.
    function verify(bytes32 key, bytes32 msg32, bytes calldata proof) public pure returns (bool) {
        if (proof.length != PK_LEN + SIG_LEN || keccak256(proof[:PK_LEN]) != key) return false;
        return _verify(bytes20(proof[0:20]), bytes20(proof[20:40]), msg32, proof[PK_LEN:]);
    }

    // ── `verify` ──

    function _verify(bytes20 p, bytes20 root, bytes32 msg32, bytes calldata sig) internal pure returns (bool) {
        (uint256 index, uint256 indices) = _digest(bytes20(sig[0:20]), p, root, msg32);
        bytes20 m = _forsPkFromSig(sig, p, index, indices);
        bool ok;
        for (uint256 layer = 0; layer < 3; layer++) {
            (ok, m) = _verifyLayer(sig, p, index, layer, m);
            if (!ok) return false;
        }
        return m == root;
    }

    /// `digest R P root m`: the 30-bit hypertree index, and the 17 FORS indices (10 bits each, most significant
    /// first) left in the top 170 bits of the returned word.
    function _digest(bytes20 r, bytes20 p, bytes20 root, bytes32 msg32)
        internal
        pure
        returns (uint256 index, uint256 indices)
    {
        bytes32 d = keccak256(abi.encodePacked(r, p, root, FRAME, msg32, bytes8(0)));
        uint256 top = (uint256(d) >> 48) % (1 << 25); // bytes 22 to 25
        index = top * 32 + (uint256(uint8(d[26])) % 32);
        indices = uint256(d);
    }

    function _forsIndex(uint256 indices, uint256 c) internal pure returns (uint256) {
        return (indices >> (256 - FORS_HEIGHT * (c + 1))) & ((1 << FORS_HEIGHT) - 1);
    }

    /// `forsPkFromSig`: each FORS tree's root from its opening, tree 0 first, then `th` over the roots.
    function _forsPkFromSig(bytes calldata sig, bytes20 p, uint256 index, uint256 indices)
        internal
        pure
        returns (bytes20)
    {
        uint256 tree = index >> 5;
        uint256 leaf = index & 31;
        bytes memory roots = _buffer(FORS_TREES);
        for (uint256 c = 0; c < FORS_TREES; c++) {
            uint256 at = N + c * OPENING;
            uint256 s = _forsIndex(indices, c);
            bytes20 node = _th(p, _adrs(0, tree, ADRS_FORS_TREE, leaf, 0, (c << FORS_HEIGHT) + s), bytes20(sig[at:at + N]));
            for (uint256 z = 0; z < FORS_HEIGHT; z++) {
                bytes20 sibling = bytes20(sig[at + N + z * N:at + 2 * N + z * N]);
                uint256 h = z + 1;
                bytes22 a = _adrs(0, tree, ADRS_FORS_TREE, leaf, h, (c << (FORS_HEIGHT - h)) + (s >> h));
                node = ((s >> z) & 1) == 0 ? _th2(p, a, node, sibling) : _th2(p, a, sibling, node);
            }
            _put(roots, c, node);
        }
        return _thN(p, _adrs(0, tree, ADRS_FORS_ROOTS, leaf, 0, 0), roots);
    }

    /// `verifyLayer`: the root one hypertree layer's signature reaches from `m`; false if its digits do not sum to
    /// the target.
    function _verifyLayer(bytes calldata sig, bytes20 p, uint256 index, uint256 layer, bytes20 m)
        internal
        pure
        returns (bool, bytes20)
    {
        uint256 shift = layer * 5; // heights 5, 5, 20: layers start at bits 0, 5, 10
        uint256 height = layer == 2 ? 20 : 5;
        uint256 tree = (index >> shift) >> height;
        uint256 leaf = (index >> shift) & ((1 << height) - 1);
        uint256 at = 3760 + layer * 904; // R + FORS = 3760; layers 0 and 1 are 904 bytes each

        bytes32 d = keccak256(abi.encodePacked(p, _adrs(layer, tree, ADRS_ENCODING, leaf, 0, 0), m, bytes4(sig[at:at + 4])));
        uint256 sum;
        for (uint256 i = 0; i < CHAINS; i++) {
            sum += _digit(d, i);
        }
        if (sum != TARGET_SUM) return (false, bytes20(0));

        bytes20 pk = _wotsPk(sig, p, layer, tree, leaf, at, d);
        uint256 pathAt = at + WOTS_SIG;
        for (uint256 z = 0; z < height; z++) {
            bytes20 sibling = bytes20(sig[pathAt + z * N:pathAt + z * N + N]);
            bytes22 a = _adrs(layer, tree, ADRS_TREE, 0, z + 1, leaf >> (z + 1));
            pk = ((leaf >> z) & 1) == 0 ? _th2(p, a, pk, sibling) : _th2(p, a, sibling, pk);
        }
        return (true, pk);
    }

    /// The one-time public key: each chain walked from its digit to the end, then `th` over the chain ends.
    function _wotsPk(bytes calldata sig, bytes20 p, uint256 layer, uint256 tree, uint256 leaf, uint256 at, bytes32 d)
        internal
        pure
        returns (bytes20)
    {
        bytes memory ends = _buffer(CHAINS);
        for (uint256 i = 0; i < CHAINS; i++) {
            uint256 from = at + 4 + i * N;
            bytes20 v = bytes20(sig[from:from + N]);
            for (uint256 j = _digit(d, i); j < CHAIN_LENGTH - 1; j++) {
                v = _th(p, _adrs(layer, tree, ADRS_CHAIN, leaf, i, j), v);
            }
            _put(ends, i, v);
        }
        return _thN(p, _adrs(layer, tree, ADRS_WOTS_PK, leaf, 0, 0), ends);
    }

    /// `digits`: digit `i` of 40, 4 bits each, most significant first, from the untruncated hash.
    function _digit(bytes32 d, uint256 i) internal pure returns (uint256) {
        return (uint256(d) >> (252 - 4 * i)) & 0xf;
    }

    // ── `adrs` and `th` ──

    /// `adrs layer tree typ keypair word2 word3`: 1 + 8 + 1 + 4 + 4 + 4 bytes, big-endian.
    function _adrs(uint256 layer, uint256 tree, uint256 typ, uint256 keyPair, uint256 word2, uint256 word3)
        internal
        pure
        returns (bytes22)
    {
        return bytes22(
            uint176((layer << 168) | (tree << 104) | (typ << 96) | (keyPair << 64) | (word2 << 32) | word3)
        );
    }

    /// `th P address x = Trunc_N(Keccak256(P || address || x))`.
    function _th(bytes20 p, bytes22 a, bytes20 x) internal pure returns (bytes20) {
        return bytes20(keccak256(abi.encodePacked(p, a, x)));
    }

    function _th2(bytes20 p, bytes22 a, bytes20 left, bytes20 right) internal pure returns (bytes20) {
        return bytes20(keccak256(abi.encodePacked(p, a, left, right)));
    }

    function _thN(bytes20 p, bytes22 a, bytes memory xs) internal pure returns (bytes20) {
        return bytes20(keccak256(abi.encodePacked(p, a, xs)));
    }

    /// A buffer of `count` 20-byte values, with 12 spare bytes so the last 32-byte store stays inside it.
    function _buffer(uint256 count) internal pure returns (bytes memory buf) {
        buf = new bytes(count * N + 12);
        assembly {
            mstore(buf, mul(count, N))
        }
    }

    /// Writes value `i`; values are written in order, so each store's 12 trailing zero bytes are overwritten next.
    function _put(bytes memory buf, uint256 i, bytes20 v) internal pure {
        assembly {
            mstore(add(add(buf, 32), mul(i, N)), v)
        }
    }
}
