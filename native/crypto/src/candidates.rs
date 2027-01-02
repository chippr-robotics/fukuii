//! Measured only. Nothing on the JVM side may call these until a decision puts them in lib.rs.
use crate::{guarded, OK};

/// # Safety
/// `input` is hash(32) r(32) s(32) x(32) y(32); the result is 0 when the signature is good.
#[no_mangle]
pub unsafe extern "C" fn cand_p256_verify(input: *const u8) -> i32 {
    use p256::ecdsa::signature::hazmat::PrehashVerifier;
    guarded(|| {
        let b = &*input.cast::<[u8; 160]>();
        let mut k = [4u8; 65];
        k[1..].copy_from_slice(&b[96..]);
        let (Ok(sig), Ok(key)) = (
            p256::ecdsa::Signature::from_slice(&b[32..96]),
            p256::ecdsa::VerifyingKey::from_sec1_bytes(&k),
        ) else {
            return 1;
        };
        if key.verify_prehash(&b[..32], &sig).is_ok() {
            OK
        } else {
            2
        }
    })
}

/// # Safety
/// `input` points to `len` readable bytes, `out` to 32 writable ones. CRYPTOGAMS assembly.
#[no_mangle]
pub unsafe extern "C" fn cand_keccak256_asm(input: *const u8, len: u64, out: *mut u8) -> i32 {
    guarded(|| {
        let b = std::slice::from_raw_parts(input, len as usize);
        (*out.cast::<[u8; 32]>())
            .copy_from_slice(&<keccak_asm::Keccak256 as keccak_asm::Digest>::digest(b));
        OK
    })
}
