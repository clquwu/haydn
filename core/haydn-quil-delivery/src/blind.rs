//! Vouchers that a server signs without seeing them: the VOPRF with ristretto255 and SHA-512 from RFC 9497.
//!
//! The phone makes a random number, hides it, and has it signed for its own account. Later another account pays with
//! the number and what came out of it. The server recognizes its own work, but not for whom it was. The proof shows
//! that it used the same key as for everybody else: with a key of its own for each phone it could tell them apart.
//!
//! The server's half is services/haydn-relay/src/blind.rs in haydn-nodes.

use curve25519_dalek::constants::RISTRETTO_BASEPOINT_POINT;
use curve25519_dalek::ristretto::{CompressedRistretto, RistrettoPoint};
use curve25519_dalek::scalar::Scalar;
use curve25519_dalek::traits::{Identity, IsIdentity};
use sha2::{Digest, Sha512};

const CONTEXT: &[u8] = b"OPRFV1-\x01-ristretto255-SHA512";

/// A number that is being signed. Nobody else may see [`Hidden::input`] or [`Hidden::blind`] before it is spent.
pub struct Hidden {
    pub input: [u8; 32],
    pub blind: Scalar,
    pub shown: [u8; 32],
}

/// Two bytes for the length, then the bytes.
fn part(out: &mut Vec<u8>, bytes: &[u8]) {
    out.extend_from_slice(&(bytes.len() as u16).to_be_bytes());
    out.extend_from_slice(bytes);
}

/// `expand_message_xmd` from RFC 9380 for 64 bytes, which is one block of SHA-512.
fn uniform(message: &[u8], purpose: &[u8]) -> [u8; 64] {
    let tag = [purpose, CONTEXT].concat();
    let tag_length = [tag.len() as u8];
    let first = Sha512::new().chain_update([0; 128]).chain_update(message).chain_update([0, 64, 0]).chain_update(&tag).chain_update(tag_length).finalize();
    Sha512::new().chain_update(first).chain_update([1]).chain_update(&tag).chain_update(tag_length).finalize().into()
}

fn to_point(input: &[u8]) -> RistrettoPoint {
    RistrettoPoint::from_uniform_bytes(&uniform(input, b"HashToGroup-"))
}

fn to_scalar(message: &[u8]) -> Scalar {
    Scalar::from_bytes_mod_order_wide(&uniform(message, b"HashToScalar-"))
}

fn read_point(bytes: &[u8]) -> Option<RistrettoPoint> {
    CompressedRistretto::from_slice(bytes).ok()?.decompress().filter(|point| !point.is_identity())
}

fn read_scalar(bytes: &[u8]) -> Option<Scalar> {
    Option::from(Scalar::from_canonical_bytes(bytes.try_into().ok()?))
}

/// What the proof is about: all of them at once, each with a factor that nobody can choose.
fn together(key: &[u8; 32], shown: &[[u8; 32]], signed: &[[u8; 32]], points: &[(RistrettoPoint, RistrettoPoint)]) -> (RistrettoPoint, RistrettoPoint) {
    let mut about = Vec::new();
    part(&mut about, key);
    part(&mut about, &[b"Seed-", CONTEXT].concat());
    let seed = Sha512::digest(&about);
    let mut sums = (RistrettoPoint::identity(), RistrettoPoint::identity());
    for (i, (before, after)) in points.iter().enumerate() {
        let mut one = Vec::new();
        part(&mut one, &seed);
        one.extend_from_slice(&(i as u16).to_be_bytes());
        part(&mut one, &shown[i]);
        part(&mut one, &signed[i]);
        one.extend_from_slice(b"Composite");
        let factor = to_scalar(&one);
        sums = (sums.0 + factor * before, sums.1 + factor * after);
    }
    sums
}

fn challenge(key: &[u8; 32], points: [RistrettoPoint; 4]) -> Scalar {
    let mut about = Vec::new();
    part(&mut about, key);
    for point in points {
        part(&mut about, point.compress().as_bytes());
    }
    about.extend_from_slice(b"Challenge");
    to_scalar(&about)
}

pub fn hide(input: [u8; 32], random: [u8; 64]) -> Hidden {
    let blind = Scalar::from_bytes_mod_order_wide(&random);
    Hidden { shown: (blind * to_point(&input)).compress().to_bytes(), input, blind }
}

/// What the server made of them, and the proof for all. Gives what each one is spent with, or nothing if any of it is wrong.
pub fn finish(key: &[u8; 32], hidden: &[Hidden], signed: &[[u8; 32]], proof: &[u8; 64]) -> Option<Vec<[u8; 64]>> {
    finish_all(key, &hidden.iter().map(|one| (&one.input[..], one.blind, one.shown)).collect::<Vec<_>>(), signed, proof)
}

/// The same with everything in one row, as Kotlin has it: 96 bytes for each number, 32 for what was signed.
pub fn open(key: &[u8], hidden: &[u8], signed: &[u8], proof: &[u8]) -> Option<Vec<u8>> {
    let rows = hidden.chunks(96).map(|row| {
        let [input, blind, shown] = [0, 32, 64].map(|at| row.get(at..at + 32));
        Some(Hidden { input: input?.try_into().ok()?, blind: read_scalar(blind?)?, shown: shown?.try_into().ok()? })
    });
    let signed: Vec<[u8; 32]> = signed.chunks(32).map(|one| one.try_into().ok()).collect::<Option<_>>()?;
    finish(key.try_into().ok()?, &rows.collect::<Option<Vec<_>>>()?, &signed, proof.try_into().ok()?).map(|all| all.concat())
}

fn finish_all(key: &[u8; 32], hidden: &[(&[u8], Scalar, [u8; 32])], signed: &[[u8; 32]], proof: &[u8; 64]) -> Option<Vec<[u8; 64]>> {
    if hidden.is_empty() || hidden.len() != signed.len() || hidden.len() > usize::from(u16::MAX) {
        return None;
    }
    let public = read_point(key)?;
    let shown: Vec<_> = hidden.iter().map(|one| one.2).collect();
    let points = shown.iter().zip(signed).map(|(before, after)| Some((read_point(before)?, read_point(after)?))).collect::<Option<Vec<_>>>()?;
    let (before, after) = together(key, &shown, signed, &points);
    let (c, s) = (read_scalar(&proof[..32])?, read_scalar(&proof[32..])?);
    if challenge(key, [before, after, s * RISTRETTO_BASEPOINT_POINT + c * public, s * before + c * after]) != c {
        return None;
    }
    Some(points.iter().zip(hidden).map(|((_, after), (input, blind, _))| {
        let mut last = Vec::new();
        part(&mut last, input);
        part(&mut last, (blind.invert() * after).compress().as_bytes());
        last.extend_from_slice(b"Finalize");
        Sha512::digest(&last).into()
    }).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bytes<const N: usize>(text: &str) -> [u8; N] {
        hex::decode(text).unwrap().try_into().unwrap()
    }

    const KEY: &str = "c803e2cc6b05fc15064549b5920659ca4a77b2cca6f04f6b357009335476ad4e";

    struct Example {
        input: &'static str,
        blind: &'static str,
        shown: &'static str,
        signed: &'static str,
        output: &'static str,
    }

    /// RFC 9497, A.1.2: the first alone, the second alone, and both together, with their proofs.
    const FIRST: Example = Example {
        input: "00",
        blind: "64d37aed22a27f5191de1c1d69fadb899d8862b58eb4220029e036ec4c1f6706",
        shown: "863f330cc1a1259ed5a5998a23acfd37fb4351a793a5b3c090b642ddc439b945",
        signed: "aa8fa048764d5623868679402ff6108d2521884fa138cd7f9c7669a9a014267e",
        output: "b58cfbe118e0cb94d79b5fd6a6dafb98764dff49c14e1770b566e42402da1a7da4d8527693914139caee5bd03903af43a491351d23b430948dd50cde10d32b3c",
    };
    const SECOND: Example = Example {
        input: "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a",
        blind: "64d37aed22a27f5191de1c1d69fadb899d8862b58eb4220029e036ec4c1f6706",
        shown: "cc0b2a350101881d8a4cba4c80241d74fb7dcbfde4a61fde2f91443c2bf9ef0c",
        signed: "60a59a57208d48aca71e9e850d22674b611f752bed48b36f7a91b372bd7ad468",
        output: SECOND_OUTPUT,
    };
    const SECOND_WITH_ANOTHER_BLIND: Example = Example {
        input: "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a",
        blind: "222a5e897cf59db8145db8d16e597e8facb80ae7d4e26d9881aa6f61d645fc0e",
        shown: "90a0145ea9da29254c3a56be4fe185465ebb3bf2a1801f7124bbbadac751e654",
        signed: "cc5ac221950a49ceaa73c8db41b82c20372a4c8d63e5dded2db920b7eee36a2a",
        output: SECOND_OUTPUT,
    };
    const SECOND_OUTPUT: &str = "8a9a2f3c7f085b65933594309041fc1898d42d0858e59f90814ae90571a6df60356f4610bf816f27afdd84f47719e480906d27ecd994985890e5f539e7ea74b6";
    const PROOFS: [&str; 3] = [
        "ddef93772692e535d1a53903db24367355cc2cc78de93b3be5a8ffcc6985dd066d4346421d17bf5117a2a1ff0fcb2a759f58a539dfbe857a40bce4cf49ec600d",
        "401a0da6264f8cf45bb2f5264bc31e109155600babb3cd4e5af7d181a2c9dc0a67154fabf031fd936051dec80b0b6ae29c9503493dde7393b722eafdf5a50b02",
        "cc203910175d786927eeb44ea847328047892ddf8590e723c37205cb74600b0a5ab5337c8eb4ceae0494c2cf89529dcf94572ed267473d567aeed6ab873dee08",
    ];

    fn check(examples: &[&Example], proof: &str) {
        let inputs: Vec<_> = examples.iter().map(|one| hex::decode(one.input).unwrap()).collect();
        let hidden: Vec<_> = examples.iter().zip(&inputs).map(|(one, input)| {
            let blind = read_scalar(&bytes::<32>(one.blind)).unwrap();
            let shown = (blind * to_point(input)).compress().to_bytes();
            assert_eq!(hex::encode(shown), one.shown);
            (&input[..], blind, shown)
        }).collect();
        let signed: Vec<_> = examples.iter().map(|one| bytes::<32>(one.signed)).collect();
        let outputs = finish_all(&bytes(KEY), &hidden, &signed, &bytes(proof)).unwrap();
        assert_eq!(outputs.iter().map(hex::encode).collect::<Vec<_>>(), examples.iter().map(|one| one.output).collect::<Vec<_>>());
        // Nothing wrong gets through: another key, another proof, or something else signed.
        assert!(finish_all(&RISTRETTO_BASEPOINT_POINT.compress().to_bytes(), &hidden, &signed, &bytes(proof)).is_none());
        for at in [0, 31, 32, 63] {
            let mut wrong = bytes::<64>(proof);
            wrong[at] ^= 1;
            assert!(finish_all(&bytes(KEY), &hidden, &signed, &wrong).is_none());
        }
        for i in 0..signed.len() {
            let mut wrong = signed.clone();
            wrong[i] = RISTRETTO_BASEPOINT_POINT.compress().to_bytes();
            assert!(finish_all(&bytes(KEY), &hidden, &wrong, &bytes(proof)).is_none());
            wrong[i] = [0; 32];
            assert!(finish_all(&bytes(KEY), &hidden, &wrong, &bytes(proof)).is_none(), "the point that hides nothing");
        }
        assert!(finish_all(&bytes(KEY), &hidden, &signed[1..], &bytes(proof)).is_none());
    }

    #[test]
    fn it_follows_the_standard() {
        check(&[&FIRST], PROOFS[0]);
        check(&[&SECOND], PROOFS[1]);
        check(&[&FIRST, &SECOND_WITH_ANOTHER_BLIND], PROOFS[2]);
        assert!(finish(&bytes(KEY), &[], &[], &bytes(PROOFS[0])).is_none());
    }

    #[test]
    fn rows_of_bytes_give_the_same() {
        let hidden = hide([3; 32], [4; 64]);
        let secret = Scalar::from(5u8);
        let row = [hidden.input, hidden.blind.to_bytes(), hidden.shown].concat();
        // Without the proof of a real server, only that nothing broken gets through.
        let signed = (secret * read_point(&hidden.shown).unwrap()).compress().to_bytes();
        let key = (secret * RISTRETTO_BASEPOINT_POINT).compress().to_bytes();
        for (key, row, signed, proof) in [(&key[..], &row[..], &signed[..], &[1; 64][..]), (&key[..31], &row, &signed, &[1; 64]), (&key, &row[..95], &signed, &[1; 64]), (&key, &row, &signed[..31], &[1; 64]), (&key, &row, &signed, &[1; 63]), (&key, &[], &[], &[1; 64])] {
            assert!(open(key, row, signed, proof).is_none());
        }
    }

    #[test]
    fn what_the_server_sees_says_nothing_about_the_number() {
        let [a, b] = [1, 2].map(|random| hide([7; 32], [random; 64]));
        assert_ne!(a.shown, b.shown);
        assert_eq!((a.input, b.input), ([7; 32], [7; 32]));
    }
}
