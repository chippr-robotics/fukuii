//! EIP-196 and EIP-197 on arkworks. Every check the EIPs ask for is made here: a coordinate at or above the field
//! modulus, a point off the curve and a G2 point outside the subgroup are errors, and (0, 0) is the point at infinity.
use ark_bn254::{g1, Bn254, Fq, Fq2, Fr, G1Affine, G1Projective, G2Affine};
use ark_ec::{
    pairing::{MillerLoopOutput, Pairing},
    scalar_mul::glv::GLVConfig,
    AffineRepr, CurveGroup,
};
use ark_ff::{BigInt, BigInteger, One, PrimeField, Zero};

pub const G1: usize = 64;
pub const PAIR: usize = 192;

/// Pairs prepared at a time. A prepared pair takes about 20 KB, so an input of any length needs little over 1 MB.
const BATCH: usize = 64;

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Error {
    /// A coordinate is not below the field modulus.
    Field,
    /// The point is not on the curve.
    Curve,
    /// The G2 point is not in the subgroup of order r.
    Subgroup,
    /// The pairing input is not a whole number of pairs.
    Length,
}

fn limbs(bytes: &[u8]) -> BigInt<4> {
    let mut out = [0u64; 4];
    for (i, limb) in out.iter_mut().enumerate() {
        let at = 32 - 8 * (i + 1);
        *limb = u64::from_be_bytes(bytes[at..at + 8].try_into().expect("8 bytes"));
    }
    BigInt::new(out)
}

fn fq(bytes: &[u8]) -> Result<Fq, Error> {
    // `from_bigint` is None for a value at or above the modulus
    Fq::from_bigint(limbs(bytes)).ok_or(Error::Field)
}

/// The scalar of ecMul may be any 256-bit number; G1 has prime order r, so it is reduced modulo r.
fn scalar(bytes: &[u8]) -> Fr {
    Fr::from_be_bytes_mod_order(bytes)
}

fn g1_point(bytes: &[u8]) -> Result<G1Affine, Error> {
    let (x, y) = (fq(&bytes[..32])?, fq(&bytes[32..64])?);
    if x.is_zero() && y.is_zero() {
        return Ok(G1Affine::zero());
    }
    let p = G1Affine::new_unchecked(x, y);
    // the cofactor of G1 is 1, so a point on the curve is in the group
    if p.is_on_curve() {
        Ok(p)
    } else {
        Err(Error::Curve)
    }
}

/// EIP-197 writes an Fp2 element with its imaginary part first.
fn g2_point(bytes: &[u8]) -> Result<G2Affine, Error> {
    let x = {
        let (im, re) = (fq(&bytes[..32])?, fq(&bytes[32..64])?);
        Fq2::new(re, im)
    };
    let y = {
        let (im, re) = (fq(&bytes[64..96])?, fq(&bytes[96..128])?);
        Fq2::new(re, im)
    };
    if x.is_zero() && y.is_zero() {
        return Ok(G2Affine::zero());
    }
    let p = G2Affine::new_unchecked(x, y);
    if !p.is_on_curve() {
        Err(Error::Curve)
    } else if !p.is_in_correct_subgroup_assuming_on_curve() {
        Err(Error::Subgroup)
    } else {
        Ok(p)
    }
}

fn write(p: G1Projective, out: &mut [u8; G1]) {
    let p = p.into_affine();
    match p.xy() {
        None => out.fill(0),
        Some((x, y)) => {
            out[..32].copy_from_slice(&x.into_bigint().to_bytes_be());
            out[32..].copy_from_slice(&y.into_bigint().to_bytes_be());
        }
    }
}

/// ecAdd: `input` is exactly 128 bytes, padded or cut by the caller.
pub fn add(input: &[u8; 128], out: &mut [u8; G1]) -> Result<(), Error> {
    let (a, b) = (g1_point(&input[..64])?, g1_point(&input[64..])?);
    write(a + b, out);
    Ok(())
}

/// ecMul: `input` is exactly 96 bytes, padded or cut by the caller.
pub fn mul(input: &[u8; 96], out: &mut [u8; G1]) -> Result<(), Error> {
    let p = g1_point(&input[..64])?;
    // the curve's endomorphism (GLV): 118 us against 163 us for double-and-add on an i5-4430
    write(
        <g1::Config as GLVConfig>::glv_mul_projective(p.into(), scalar(&input[64..])),
        out,
    );
    Ok(())
}

/// The pairing check: true when the product of the pairings is one. No pairs is true. Every pair is checked, a pair
/// with a point at infinity too, before that pair is left out of the product.
pub fn pairing(input: &[u8]) -> Result<bool, Error> {
    if !input.len().is_multiple_of(PAIR) {
        return Err(Error::Length);
    }
    let mut product = None;
    for batch in input.chunks(PAIR * BATCH) {
        let (mut ps, mut qs) = (Vec::with_capacity(BATCH), Vec::with_capacity(BATCH));
        for pair in batch.chunks_exact(PAIR) {
            let (p, q) = (g1_point(&pair[..64])?, g2_point(&pair[64..])?);
            if !p.is_zero() && !q.is_zero() {
                ps.push(p);
                qs.push(q);
            }
        }
        if !ps.is_empty() {
            let f = Bn254::multi_miller_loop(ps, qs).0;
            product = Some(product.map_or(f, |p| p * f));
        }
    }
    Ok(match product {
        None => true,
        Some(f) => Bn254::final_exponentiation(MillerLoopOutput(f))
            .expect("a Miller loop's output is not zero")
            .0
            .is_one(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use ark_bn254::G2Projective;
    use ark_ec::PrimeGroup;

    fn point(p: G1Affine) -> [u8; 64] {
        let mut o = [0; 64];
        write(p.into(), &mut o);
        o
    }

    fn twist(q: G2Affine) -> [u8; 128] {
        let (x, y) = q.xy().expect("not infinity");
        let mut o = [0; 128];
        for (i, f) in [x.c1, x.c0, y.c1, y.c0].iter().enumerate() {
            o[32 * i..32 * (i + 1)].copy_from_slice(&f.into_bigint().to_bytes_be());
        }
        o
    }

    /// Plain double-and-add over the curve formulas: no endomorphism, no windows, no reduction of the scalar.
    fn double_and_add<G: CurveGroup>(p: G, k: &[u8]) -> G {
        let mut acc = G::zero();
        for bit in k.iter().flat_map(|b| (0..8).rev().map(move |i| b >> i & 1)) {
            acc.double_in_place();
            if bit == 1 {
                acc += p;
            }
        }
        acc
    }

    /// splitmix64: a fixed sequence, so a failure repeats.
    fn random32(seed: &mut u64) -> [u8; 32] {
        let mut o = [0; 32];
        for c in o.chunks_exact_mut(8) {
            *seed = seed.wrapping_add(0x9e37_79b9_7f4a_7c15);
            let mut z = *seed;
            z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
            z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
            c.copy_from_slice(&(z ^ (z >> 31)).to_be_bytes());
        }
        o
    }

    fn pairs(ps: &[(&[u8], &[u8])]) -> Vec<u8> {
        ps.iter().flat_map(|(p, q)| [*p, *q].concat()).collect()
    }

    #[test]
    fn a_pair_with_infinity_does_not_decide_the_others() {
        let (p, q) = (point(G1Affine::generator()), twist(G2Affine::generator()));
        assert_eq!(pairing(&pairs(&[(&[0; 64], &q), (&p, &q)])), Ok(false));
        assert_eq!(pairing(&pairs(&[(&p, &q), (&p, &[0; 128])])), Ok(false));
        assert_eq!(
            pairing(&pairs(&[
                (&point(-G1Affine::generator()), &q),
                (&[0; 64], &q),
                (&p, &q)
            ])),
            Ok(true)
        );
    }

    #[test]
    fn the_product_runs_over_every_batch() {
        let (p, q) = (point(G1Affine::generator()), twist(G2Affine::generator()));
        let minus = point(-G1Affine::generator());
        for n in [BATCH - 1, BATCH, BATCH + 1, 2 * BATCH, 3 * BATCH + 5] {
            // n times (G, Q), then n times (-G, Q): a batch alone does not hold
            let mut all = vec![(&p[..], &q[..]); n];
            all.extend(vec![(&minus[..], &q[..]); n]);
            assert_eq!(pairing(&pairs(&all)), Ok(true), "{n}");
            assert_eq!(pairing(&pairs(&all[1..])), Ok(false), "{n}");
            // a batch of nothing but infinity, and a bad pair in the last one
            all.extend(vec![(&[0; 64][..], &q[..]); BATCH]);
            assert_eq!(pairing(&pairs(&all)), Ok(true), "{n}");
            assert!(pairing(&[pairs(&all[..2 * n]), [1; 192].to_vec()].concat()).is_err());
        }
    }

    #[test]
    fn no_pairs_hold_and_a_cut_pair_is_refused() {
        assert_eq!(pairing(&[]), Ok(true));
        assert_eq!(pairing(&[0; 191]), Err(Error::Length));
    }

    #[test]
    fn coordinates_at_or_above_the_modulus_are_refused() {
        let p: [u8; 32] = Fq::MODULUS.to_bytes_be().try_into().unwrap();
        let mut i = [0; 128];
        i[..32].copy_from_slice(&p);
        assert_eq!(add(&i, &mut [0; 64]), Err(Error::Field));
        i[..32].fill(0xff);
        assert_eq!(add(&i, &mut [0; 64]), Err(Error::Field));
    }

    #[test]
    fn points_off_the_curve_or_outside_the_subgroup_are_refused() {
        let mut i = [0; 96];
        (i[31], i[63]) = (1, 3);
        assert_eq!(mul(&i, &mut [0; 64]), Err(Error::Curve));
        // Points of the twist, sorted by multiplying by r, not by the endomorphism check under test. They are met while
        // the other point of the pair is infinity, where a skipped check would go unnoticed.
        let (mut x, mut outside) = (Fq2::one(), 0);
        while outside < 50 {
            x += Fq2::one();
            let Some(q) = G2Affine::get_point_from_x_unchecked(x, false) else {
                continue;
            };
            let in_group =
                double_and_add(G2Projective::from(q), &Fr::MODULUS.to_bytes_be()).is_zero();
            let want = if in_group {
                Ok(true)
            } else {
                Err(Error::Subgroup)
            };
            assert_eq!(pairing(&pairs(&[(&[0; 64], &twist(q))])), want, "{x}");
            outside += usize::from(!in_group);
            // the same point with its cofactor cleared is accepted
            let cleared = q.clear_cofactor();
            assert!(
                double_and_add(G2Projective::from(cleared), &Fr::MODULUS.to_bytes_be()).is_zero()
            );
            assert_eq!(pairing(&pairs(&[(&[0; 64], &twist(cleared))])), Ok(true));
        }
    }

    #[test]
    fn scalars_are_reduced_and_every_window_edge_agrees_with_double_and_add() {
        let g = point(G1Affine::generator());
        let r = Fr::MODULUS.to_bytes_be();
        let mut cases = vec![vec![0; 32], r.clone(), vec![0xff; 32]];
        for bit in 0..256 {
            let mut k = vec![0; 32];
            k[31 - bit / 8] = 1 << (bit % 8);
            cases.push(k);
        }
        for k in cases {
            let (mut out, mut want) = ([0; 64], [0; 64]);
            assert_eq!(
                mul(&[&g[..], &k].concat().try_into().unwrap(), &mut out),
                Ok(())
            );
            write(double_and_add(G1Projective::generator(), &k), &mut want);
            assert_eq!(out, want, "{k:?}");
        }
    }

    /// 10^5 random scalars, each on the point the last one gave: the GLV multiply is the consensus path.
    #[test]
    fn glv_agrees_with_double_and_add_on_random_scalars() {
        let (mut seed, mut p) = (0x4675_6b75_6969, G1Affine::generator());
        for _ in 0..100_000 {
            let k = random32(&mut seed);
            let mut out = [0; 64];
            assert_eq!(
                mul(&[&point(p)[..], &k].concat().try_into().unwrap(), &mut out),
                Ok(())
            );
            let want = double_and_add(G1Projective::from(p), &k).into_affine();
            assert_eq!(out, point(want), "{k:?}");
            p = want;
        }
    }
}
