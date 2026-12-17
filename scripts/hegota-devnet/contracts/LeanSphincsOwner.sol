// SPDX-License-Identifier: Apache-2.0
pragma solidity 0.8.28;

/// @title An account owner whose signature is leanSPHINCS, checked through EIP-1271 (B-992).
/// @notice Safe v1.4.1 calls the legacy form `isValidSignature(bytes data, bytes sig)`, magic 0x20c13b0b, with the
/// EIP-712 pre-image as `data`; newer callers use `isValidSignature(bytes32 hash, bytes sig)`, magic 0x1626ba7e. Both
/// are here: the legacy one checks the signature over `keccak256(data)`, which is the hash the Safe signs.
///
/// The signature bytes are EIP-8141's leanSPHINCS proof, `pk (36) || signature (5646)`, and the contract stores
/// `keccak256(pk)`, as the devnet's frame wallet does. The signed message is the 32-byte hash followed by four zero
/// bytes, which is EIP-8141's `LEANSPHINCS_VERIFIER` rule; one signer serves both paths.
///
/// EIP-8141's protocol verifier cannot be called from here: only a PROOF frame evaluates it, and any other call to its
/// address halts. So verification is EVM code: a port, definition by definition, of fukuii's
/// `crypto/leansphincs/LeanSphincs.scala`, which ports ethereum/lean-sphincs `formal/Scheme/Spec.lean` at commit
/// e03316dff00781c6e11a9ddaba15d3f6b63a87d5 (`verify`, `verifyLayer`, `digits`, `forsPkFromSig`, `digest`, `position`,
/// `climb`, `adrs`, `th`). Parameters: n 18, hypertree heights 5.5.18, FORS k 16 a 10, WOTS w 16 v 36, target sum 340.
///
/// A wrong length, a wrong key or a bad signature answers a non-magic value; nothing reverts, so a Safe reports its
/// own GS024 for every refusal.
contract LeanSphincsOwner {
    bytes4 internal constant MAGIC = 0x1626ba7e;
    bytes4 internal constant LEGACY_MAGIC = 0x20c13b0b;
    bytes4 internal constant REFUSED = 0xffffffff;

    uint256 internal constant PK_LEN = 36;
    uint256 internal constant SIG_LEN = 5646;
    uint256 internal constant N = 18;
    uint256 internal constant FORS_TREES = 16;
    uint256 internal constant FORS_HEIGHT = 10;
    uint256 internal constant OPENING = 198; // (FORS_HEIGHT + 1) * N
    uint256 internal constant CHAINS = 36;
    uint256 internal constant CHAIN_LENGTH = 16;
    uint256 internal constant TARGET_SUM = 340;
    uint256 internal constant WOTS_SIG = 652; // counter (4) + CHAINS * N

    // Address types (Spec.lean `AdrsType`).
    uint256 internal constant ADRS_CHAIN = 0;
    uint256 internal constant ADRS_WOTS_PK = 1;
    uint256 internal constant ADRS_TREE = 2;
    uint256 internal constant ADRS_FORS_TREE = 3;
    uint256 internal constant ADRS_FORS_ROOTS = 4;
    uint256 internal constant ADRS_ENCODING = 7;

    /// `0x00 || len(context) || context`: the domain frame the message digest hashes.
    bytes internal constant FRAME = "\x00\x28leanSPHINCS:n18:h5.5.18:k16a10w16v36T340";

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

    /// EIP-8141's leanSPHINCS claim: `proof` is `pk || signature`, `keccak256(pk) == key`, and the signature verifies
    /// over `msg32 || 0x00000000`.
    function verify(bytes32 key, bytes32 msg32, bytes calldata proof) public pure returns (bool) {
        if (proof.length != PK_LEN + SIG_LEN || keccak256(proof[:PK_LEN]) != key) return false;
        return _verify(bytes18(proof[0:18]), bytes18(proof[18:36]), msg32, proof[PK_LEN:]);
    }

    // ── Spec.lean `verify` ──

    function _verify(bytes18 p, bytes18 root, bytes32 msg32, bytes calldata sig) internal pure returns (bool) {
        (uint256 index, uint256 indices) = _digest(bytes18(sig[0:18]), p, root, msg32);
        bytes18 m = _forsPkFromSig(sig, p, index, indices);
        bool ok;
        for (uint256 layer = 0; layer < 3; layer++) {
            (ok, m) = _verifyLayer(sig, p, index, layer, m);
            if (!ok) return false;
        }
        return m == root;
    }

    /// `digest R P root m`: the 28-bit hypertree index, and the 16 FORS indices (10 bits each, most significant
    /// first) left in the top 160 bits of the returned word.
    function _digest(bytes18 r, bytes18 p, bytes18 root, bytes32 msg32)
        internal
        pure
        returns (uint256 index, uint256 indices)
    {
        bytes32 d = keccak256(abi.encodePacked(r, p, root, FRAME, msg32, bytes4(0)));
        uint256 top = ((uint256(uint8(d[20])) << 16) | (uint256(uint8(d[21])) << 8) | uint256(uint8(d[22]))) % (1 << 23);
        index = top * 32 + (uint256(uint8(d[23])) % 32);
        indices = uint256(d);
    }

    function _forsIndex(uint256 indices, uint256 c) internal pure returns (uint256) {
        return (indices >> (256 - FORS_HEIGHT * (c + 1))) & ((1 << FORS_HEIGHT) - 1);
    }

    /// `forsPkFromSig`: each FORS tree's root from its opening, tree 0 first, then `th` over the roots.
    function _forsPkFromSig(bytes calldata sig, bytes18 p, uint256 index, uint256 indices)
        internal
        pure
        returns (bytes18)
    {
        uint256 tree = index >> 5;
        uint256 leaf = index & 31;
        bytes memory roots = _buffer(FORS_TREES);
        for (uint256 c = 0; c < FORS_TREES; c++) {
            uint256 at = N + c * OPENING;
            uint256 s = _forsIndex(indices, c);
            bytes18 node = _th(p, _adrs(0, tree, ADRS_FORS_TREE, leaf, 0, (c << FORS_HEIGHT) + s), bytes18(sig[at:at + N]));
            for (uint256 z = 0; z < FORS_HEIGHT; z++) {
                bytes18 sibling = bytes18(sig[at + N + z * N:at + 2 * N + z * N]);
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
    function _verifyLayer(bytes calldata sig, bytes18 p, uint256 index, uint256 layer, bytes18 m)
        internal
        pure
        returns (bool, bytes18)
    {
        uint256 shift = layer * 5; // heights 5, 5, 18: layers start at bits 0, 5, 10
        uint256 height = layer == 2 ? 18 : 5;
        uint256 tree = (index >> shift) >> height;
        uint256 leaf = (index >> shift) & ((1 << height) - 1);
        uint256 at = 3186 + layer * 742; // R + FORS = 3186; layers 0 and 1 are 742 bytes each

        bytes32 d = keccak256(abi.encodePacked(p, _adrs(layer, tree, ADRS_ENCODING, leaf, 0, 0), m, bytes4(sig[at:at + 4])));
        uint256 sum;
        for (uint256 i = 0; i < CHAINS; i++) {
            sum += _digit(d, i);
        }
        if (sum != TARGET_SUM) return (false, bytes18(0));

        bytes18 pk = _wotsPk(sig, p, layer, tree, leaf, at, d);
        uint256 pathAt = at + WOTS_SIG;
        for (uint256 z = 0; z < height; z++) {
            bytes18 sibling = bytes18(sig[pathAt + z * N:pathAt + z * N + N]);
            bytes22 a = _adrs(layer, tree, ADRS_TREE, 0, z + 1, leaf >> (z + 1));
            pk = ((leaf >> z) & 1) == 0 ? _th2(p, a, pk, sibling) : _th2(p, a, sibling, pk);
        }
        return (true, pk);
    }

    /// The one-time public key: each chain walked from its digit to the end, then `th` over the chain ends.
    function _wotsPk(bytes calldata sig, bytes18 p, uint256 layer, uint256 tree, uint256 leaf, uint256 at, bytes32 d)
        internal
        pure
        returns (bytes18)
    {
        bytes memory ends = _buffer(CHAINS);
        for (uint256 i = 0; i < CHAINS; i++) {
            uint256 from = at + 4 + i * N;
            bytes18 v = bytes18(sig[from:from + N]);
            for (uint256 j = _digit(d, i); j < CHAIN_LENGTH - 1; j++) {
                v = _th(p, _adrs(layer, tree, ADRS_CHAIN, leaf, i, j), v);
            }
            _put(ends, i, v);
        }
        return _thN(p, _adrs(layer, tree, ADRS_WOTS_PK, leaf, 0, 0), ends);
    }

    /// `digits`: digit `i` of 36, 4 bits each, most significant first, from the untruncated hash.
    function _digit(bytes32 d, uint256 i) internal pure returns (uint256) {
        return (uint256(d) >> (252 - 4 * i)) & 0xf;
    }

    // ── Spec.lean `adrs` and `th` ──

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
    function _th(bytes18 p, bytes22 a, bytes18 x) internal pure returns (bytes18) {
        return bytes18(keccak256(abi.encodePacked(p, a, x)));
    }

    function _th2(bytes18 p, bytes22 a, bytes18 left, bytes18 right) internal pure returns (bytes18) {
        return bytes18(keccak256(abi.encodePacked(p, a, left, right)));
    }

    function _thN(bytes18 p, bytes22 a, bytes memory xs) internal pure returns (bytes18) {
        return bytes18(keccak256(abi.encodePacked(p, a, xs)));
    }

    /// A buffer of `count` 18-byte values, with 14 spare bytes so the last 32-byte store stays inside it.
    function _buffer(uint256 count) internal pure returns (bytes memory buf) {
        buf = new bytes(count * N + 14);
        assembly {
            mstore(buf, mul(count, N))
        }
    }

    /// Writes value `i`; values are written in order, so each store's 14 trailing zero bytes are overwritten next.
    function _put(bytes memory buf, uint256 i, bytes18 v) internal pure {
        assembly {
            mstore(add(add(buf, 32), mul(i, N)), v)
        }
    }
}
