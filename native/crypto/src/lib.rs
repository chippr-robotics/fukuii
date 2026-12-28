//! The C boundary. No function here unwinds into its caller and none keeps a pointer after it returns. Results: 0 is
//! success, 1..=4 an input the precompile rejects, PANIC a fault in this library, on which the caller must use its own
//! code instead of rejecting the input.
use std::panic::{catch_unwind, AssertUnwindSafe};

pub mod bn254;
#[cfg(feature = "candidates")]
pub mod candidates;

pub const OK: i32 = 0;
pub const PANIC: i32 = -1;
/// Bumped when a signature or a meaning below changes; the JVM side refuses any other value.
pub const ABI: i32 = 1;

pub(crate) fn guarded(f: impl FnOnce() -> i32) -> i32 {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(PANIC)
}

fn code(e: bn254::Error) -> i32 {
    match e {
        bn254::Error::Field => 1,
        bn254::Error::Curve => 2,
        bn254::Error::Subgroup => 3,
        bn254::Error::Length => 4,
    }
}

#[no_mangle]
pub extern "C" fn fukuii_crypto_abi() -> i32 {
    ABI
}

/// # Safety
/// `input` points to 128 readable bytes and `out` to 64 writable ones, and they do not overlap.
#[no_mangle]
pub unsafe extern "C" fn fukuii_bn254_add(input: *const u8, out: *mut u8) -> i32 {
    guarded(|| bn254::add(&*input.cast(), &mut *out.cast()).map_or_else(code, |_| OK))
}

/// # Safety
/// `input` points to 96 readable bytes and `out` to 64 writable ones, and they do not overlap.
#[no_mangle]
pub unsafe extern "C" fn fukuii_bn254_mul(input: *const u8, out: *mut u8) -> i32 {
    guarded(|| bn254::mul(&*input.cast(), &mut *out.cast()).map_or_else(code, |_| OK))
}

/// # Safety
/// `input` points to `len` readable bytes (it may be anything when `len` is 0) and `out` to one writable byte, which
/// is set to 1 when the check holds and to 0 when it does not.
#[no_mangle]
pub unsafe extern "C" fn fukuii_bn254_pairing(input: *const u8, len: u64, out: *mut u8) -> i32 {
    guarded(|| {
        let bytes: &[u8] = if len == 0 {
            &[]
        } else {
            std::slice::from_raw_parts(input, len as usize)
        };
        bn254::pairing(bytes).map_or_else(code, |holds| {
            *out = holds as u8;
            OK
        })
    })
}

/// secp256k1 public-key recovery on bitcoin-core's libsecp256k1. 1: the signature or the recovery id is out of range;
/// 2: no key.
///
/// # Safety
/// `input` points to 97 readable bytes, hash(32) r(32) s(32) recovery id(1), and `out` to 64 writable ones, which take
/// the key as x(32) y(32). They do not overlap.
#[cfg(feature = "secp256k1")]
#[no_mangle]
pub unsafe extern "C" fn fukuii_secp256k1_recover(input: *const u8, out: *mut u8) -> i32 {
    use secp256k1::{
        ecdsa::{RecoverableSignature, RecoveryId},
        Message, SECP256K1,
    };
    guarded(|| {
        let bytes = &*input.cast::<[u8; 97]>();
        let hash: [u8; 32] = bytes[..32].try_into().expect("32 bytes");
        let Ok(id) = RecoveryId::try_from(i32::from(bytes[96])) else {
            return 1;
        };
        let Ok(signature) = RecoverableSignature::from_compact(&bytes[32..96], id) else {
            return 1;
        };
        match SECP256K1.recover_ecdsa(Message::from_digest(hash), &signature) {
            Ok(key) => {
                (*out.cast::<[u8; 64]>()).copy_from_slice(&key.serialize_uncompressed()[1..]);
                OK
            }
            Err(_) => 2,
        }
    })
}
