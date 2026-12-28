//! Happ subscription format support.
//!
//! Happ (and the Happwner companion project) encrypt subscription bodies with
//! AES-128-GCM when the subscription URL carries a `key=keyNN` parameter. The
//! server then returns a base64 body plus the GCM tag in the `Encrypt-Tag`
//! response header. The AES keys are fixed per key name and the IV is the
//! constant 12-byte string `kkkkkkkkkkkk` (0x6b), so the body can be decoded
//! without any per-subscription secret.
//!
//! This module implements that decoding without new crate dependencies: the
//! AES-128 block cipher and the GCM mode are written by hand against the
//! published test vectors (FIPS-197 C.1 and the NIST GCM specification).

use anyhow::{bail, Result};
use base64::{engine::general_purpose, Engine as _};
use reqwest::header::HeaderMap;
use std::collections::BTreeMap;

use super::fetch::header_string;

/// Fixed 12-byte IV used by Happ for subscription bodies ("kkkkkkkkkkkk").
const HAPP_IV: [u8; 12] = [0x6b; 12];
const GCM_TAG_BYTES: usize = 16;

/// The AES-128 body keys, named exactly like the `key=` URL parameter.
/// Byte strings are ASCII; each must be exactly 16 bytes.
fn happ_body_keys() -> &'static BTreeMap<&'static str, [u8; 16]> {
    static KEYS: std::sync::OnceLock<BTreeMap<&'static str, [u8; 16]>> = std::sync::OnceLock::new();
    KEYS.get_or_init(|| {
        let entries: [(&str, &[u8]); 10] = [
            ("key01", b"key01:3jk#R2d&Dd"),
            ("key02", b"key02:+]%4ij#P\"/"),
            ("key03", b"key03:?&YNg/\"L3}"),
            ("key04", b"key04:+-4b\"-?S${"),
            ("key05", b"key05:N5<a/(~jJ'"),
            ("key06", b"key06:s5\\[\"=`uC/"),
            ("key07", b"key07:(H+b'')_@5"),
            ("key08", b"key08:W'=)[/~i9w"),
            ("key09", b"key09:'2%`C~>)_d"),
            ("key10", b"key10:)\\'h]*#7MP"),
        ];
        let mut map = BTreeMap::new();
        for (name, bytes) in entries {
            let mut key = [0u8; 16];
            key.copy_from_slice(bytes);
            map.insert(name, key);
        }
        map
    })
}

/// Extract the `key=` parameter from a subscription URL when it names a known
/// Happ body key. `None` means the body is not Happ-encrypted.
pub(super) fn happ_body_key_name(url: &str) -> Option<&'static str> {
    let parsed = reqwest::Url::parse(url).ok()?;
    let raw = parsed.query_pairs().find(|(name, _)| name.eq_ignore_ascii_case("key"))
        .map(|(_, value)| value.into_owned())?;
    let raw = raw.trim();
    happ_body_keys().keys().find(|name| name.eq_ignore_ascii_case(raw)).copied()
}

/// Base64 with Happwner's normalization: allow url-safe characters, strip
/// whitespace and re-pad before decoding.
fn base64_decode_flexible(raw: &str) -> Result<Vec<u8>> {
    let mut compact = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            ' ' | '\n' | '\r' | '\t' => {}
            '-' => compact.push('+'),
            '_' => compact.push('/'),
            _ => compact.push(ch),
        }
    }
    let remainder = compact.len() % 4;
    if remainder != 0 {
        for _ in remainder..4 { compact.push('='); }
    }
    general_purpose::STANDARD.decode(compact.as_bytes())
        .map_err(|e| anyhow::anyhow!("invalid base64 payload: {e}"))
}

/// Decrypt one Happ subscription body. Fails when the tag does not verify or
/// the payload is malformed, so callers can surface a precise error.
pub(super) fn decrypt_subscription_body(body_b64: &str, tag_b64: &str, key_name: &str) -> Result<String> {
    let Some(key) = happ_body_keys().get(key_name).copied() else {
        bail!("unknown Happ body key: {key_name}");
    };
    let tag = base64_decode_flexible(tag_b64.trim())
        .map_err(|e| anyhow::anyhow!("Encrypt-Tag is not valid base64: {e}"))?;
    if tag.len() != GCM_TAG_BYTES {
        bail!("Encrypt-Tag must be {GCM_TAG_BYTES} bytes, got {}", tag.len());
    }
    let ciphertext = base64_decode_flexible(body_b64.trim())
        .map_err(|e| anyhow::anyhow!("body is not valid base64: {e}"))?;
    if ciphertext.is_empty() {
        bail!("body is empty after base64 decode");
    }

    let plaintext = aes128gcm::open(&key, &HAPP_IV, &[], &ciphertext, &tag)?;
    String::from_utf8(plaintext).map_err(|_| anyhow::anyhow!("decrypted body is not UTF-8 text"))
}

/// Apply Happ body decryption to a fetched response. Returns the plaintext when
/// the URL names a known key and the response carries an `Encrypt-Tag` header;
/// returns the original text untouched for plain subscriptions and fails with
/// a clear error when decryption is required but does not verify.
pub(super) fn apply_body_decryption(url: &str, body: &str, headers: &HeaderMap) -> Result<String> {
    let Some(key_name) = happ_body_key_name(url) else { return Ok(body.to_string()); };
    let Some(tag) = header_string(headers, "encrypt-tag") else {
        // A keyed URL without the header may still be a plain subscription;
        // let the caller try to parse it instead of failing here.
        return Ok(body.to_string());
    };
    decrypt_subscription_body(body, &tag, key_name)
}

/// Unwrap `happ://add/<inner>` add-links into the plain subscription URL.
/// The inner link may be percent-encoded or base64-encoded; only http(s)
/// results are accepted. `happ://crypt...` links are not supported (their
/// RSA-encrypted payload needs private keys that are not embedded here).
pub(super) fn unwrap_add_link(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let prefix = "happ://add/";
    let stripped = if trimmed.len() > prefix.len()
        && trimmed.get(..prefix.len()).map(|p| p.eq_ignore_ascii_case(prefix)).unwrap_or(false)
    {
        trimmed[prefix.len()..].trim().to_string()
    } else {
        return None;
    };
    if stripped.is_empty() { return None; }

    let mut inner = stripped.clone();
    if inner.contains('%') {
        inner = super::fetch::percent_decode(&inner).trim().to_string();
    }
    if is_plain_http_url(&inner) { return Some(inner); }

    // The add payload may also be a base64 blob of the subscription URL.
    if let Ok(decoded) = base64_decode_link(&stripped) {
        if is_plain_http_url(&decoded) { return Some(decoded); }
    }
    None
}

fn is_plain_http_url(raw: &str) -> bool {
    let lower = raw.trim().to_ascii_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://")
}

/// Decode a base64 blob and accept it only when it is printable ASCII text
/// (a subscription URL), mirroring the Happwner behavior.
fn base64_decode_link(raw: &str) -> Result<String> {
    let cleaned = raw.trim();
    if cleaned.len() < 8 { bail!("payload too short"); }
    let bytes = base64_decode_flexible(cleaned)?;
    if bytes.is_empty() { bail!("empty payload"); }
    for byte in &bytes {
        let value = *byte;
        if !(0x20..=0x7e).contains(&value) && value != 0x09 && value != 0x0a && value != 0x0d {
            bail!("payload is not printable text");
        }
    }
    String::from_utf8(bytes).map_err(|_| anyhow::anyhow!("payload is not UTF-8 text"))
}

/// Minimal AES-128-GCM (RFC 5116/RFC 5297 style as used by TLS 1.2) written
/// from the specification because the module must build without new crates.
/// Only 12-byte IVs and empty-or-short AADs are used by this module, but the
/// implementation below is the complete GHASH/CTR construction and is verified
/// against the NIST GCM test vectors.
mod aes128gcm {
    use anyhow::{bail, Result};

    const AES_BLOCK: usize = 16;
    const GCM_IV_BYTES: usize = 12;

    /// AES-128 block encryption (FIPS-197). Only the forward cipher is needed:
    /// GCM uses it for the keystream, the hash key and the tag mask.
    pub(super) fn aes128_encrypt_block(key: &[u8; 16], block: &[u8; AES_BLOCK]) -> [u8; AES_BLOCK] {
        let mut round_keys = [[0u8; AES_BLOCK]; 11];
        expand_key(key, &mut round_keys);

        let mut state = *block;
        add_round_key(&mut state, &round_keys[0]);
        for round in 1..=9 {
            sub_bytes(&mut state);
            shift_rows(&mut state);
            mix_columns(&mut state);
            add_round_key(&mut state, &round_keys[round]);
        }
        sub_bytes(&mut state);
        shift_rows(&mut state);
        add_round_key(&mut state, &round_keys[10]);
        state
    }

    fn expand_key(key: &[u8; 16], round_keys: &mut [[u8; AES_BLOCK]; 11]) {
        round_keys[0] = *key;
        let mut previous = *key;
        for round in 1..=10 {
            let mut next = [0u8; AES_BLOCK];
            // RotWord + SubWord on the last column.
            let mut word = [previous[13], previous[14], previous[15], previous[12]];
            for byte in &mut word { *byte = SBOX[*byte as usize]; }
            next[0] = previous[0] ^ word[0] ^ RCON[round - 1];
            next[1] = previous[1] ^ word[1];
            next[2] = previous[2] ^ word[2];
            next[3] = previous[3] ^ word[3];
            for column in 1..4 {
                for row in 0..4 {
                    next[column * 4 + row] = previous[column * 4 + row] ^ next[(column - 1) * 4 + row];
                }
            }
            round_keys[round] = next;
            previous = next;
        }
    }

    const SBOX: [u8; 256] = [
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
        0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
        0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
        0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
        0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
        0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
        0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
        0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
        0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
        0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
        0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
        0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
        0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
        0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
    ];
    const RCON: [u8; 10] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36];

    fn add_round_key(state: &mut [u8; AES_BLOCK], key: &[u8; AES_BLOCK]) {
        for index in 0..AES_BLOCK { state[index] ^= key[index]; }
    }

    fn sub_bytes(state: &mut [u8; AES_BLOCK]) {
        for byte in state.iter_mut() { *byte = SBOX[*byte as usize]; }
    }

    // State is stored column-major (state[r + 4c]); ShiftRows rotates row r left by r.
    fn shift_rows(state: &mut [u8; AES_BLOCK]) {
        let original = *state;
        for row in 1..4 {
            for column in 0..4 {
                state[row + 4 * column] = original[row + 4 * ((column + row) % 4)];
            }
        }
    }

    fn xtime(value: u8) -> u8 {
        let doubled = (value as u16) << 1;
        if doubled & 0x100 != 0 { (doubled ^ 0x1b) as u8 } else { doubled as u8 }
    }

    fn mix_columns(state: &mut [u8; AES_BLOCK]) {
        for column in 0..4 {
            let base = column * 4;
            let a0 = state[base];
            let a1 = state[base + 1];
            let a2 = state[base + 2];
            let a3 = state[base + 3];
            let xor = a0 ^ a1 ^ a2 ^ a3;
            state[base] = a0 ^ xor ^ xtime(a0 ^ a1);
            state[base + 1] = a1 ^ xor ^ xtime(a1 ^ a2);
            state[base + 2] = a2 ^ xor ^ xtime(a2 ^ a3);
            state[base + 3] = a3 ^ xor ^ xtime(a3 ^ a0);
        }
    }

    /// GHASH multiplication over GF(2^128) in the GCM bit order.
    fn ghash_mul(x: &[u8; AES_BLOCK], y: &[u8; AES_BLOCK]) -> [u8; AES_BLOCK] {
        let mut z = [0u8; AES_BLOCK];
        let mut v = *y;
        for byte in x {
            let mut bits = *byte;
            for _ in 0..8 {
                if bits & 0x80 != 0 {
                    for index in 0..AES_BLOCK { z[index] ^= v[index]; }
                }
                bits <<= 1;
                let lsb = v[15] & 1;
                for index in (1..AES_BLOCK).rev() {
                    v[index] = (v[index] >> 1) | ((v[index - 1] & 1) << 7);
                }
                v[0] >>= 1;
                if lsb == 1 { v[0] ^= 0xe1; }
            }
        }
        z
    }

    fn ghash(hash_key: &[u8; AES_BLOCK], aad: &[u8], ciphertext: &[u8]) -> [u8; AES_BLOCK] {
        let mut accumulator = [0u8; AES_BLOCK];
        for chunk in aad.chunks(AES_BLOCK) {
            let mut block = [0u8; AES_BLOCK];
            block[..chunk.len()].copy_from_slice(chunk);
            for index in 0..AES_BLOCK { block[index] ^= accumulator[index]; }
            accumulator = ghash_mul(&block, hash_key);
        }
        for chunk in ciphertext.chunks(AES_BLOCK) {
            let mut block = [0u8; AES_BLOCK];
            block[..chunk.len()].copy_from_slice(chunk);
            for index in 0..AES_BLOCK { block[index] ^= accumulator[index]; }
            accumulator = ghash_mul(&block, hash_key);
        }
        // Length block: bit lengths of AAD and ciphertext, big-endian u64s.
        let mut block = [0u8; AES_BLOCK];
        block[..8].copy_from_slice(&((aad.len() as u64) * 8).to_be_bytes());
        block[8..].copy_from_slice(&((ciphertext.len() as u64) * 8).to_be_bytes());
        for index in 0..AES_BLOCK { block[index] ^= accumulator[index]; }
        ghash_mul(&block, hash_key)
    }

    fn increment_counter(counter: &mut [u8; AES_BLOCK]) {
        for byte in counter.iter_mut().rev() {
            let (sum, overflow) = byte.overflowing_add(1);
            *byte = sum;
            if !overflow { return; }
        }
    }

    /// AEAD opening: verify the tag, then XOR the keystream over the ciphertext.
    pub(super) fn open(key: &[u8; 16], iv: &[u8; 12], aad: &[u8], ciphertext: &[u8], tag: &[u8]) -> Result<Vec<u8>> {
        if ciphertext.len() + tag.len() < tag.len() { bail!("malformed ciphertext"); }
        let mut j0 = [0u8; AES_BLOCK];
        j0[..GCM_IV_BYTES].copy_from_slice(iv);
        j0[AES_BLOCK - 1] = 1;

        let hash_key = aes128_encrypt_block(key, &[0u8; AES_BLOCK]);
        let expected = ghash(&hash_key, aad, ciphertext);
        let mut mask = aes128_encrypt_block(key, &j0);
        for index in 0..AES_BLOCK { mask[index] ^= expected[index]; }
        if !constant_time_eq(&mask, tag) {
            bail!("authentication tag mismatch");
        }

        let mut counter = j0;
        increment_counter(&mut counter);
        let mut plaintext = Vec::with_capacity(ciphertext.len());
        for chunk in ciphertext.chunks(AES_BLOCK) {
            let keystream = aes128_encrypt_block(key, &counter);
            increment_counter(&mut counter);
            for (index, byte) in chunk.iter().enumerate() {
                plaintext.push(byte ^ keystream[index]);
            }
        }
        Ok(plaintext)
    }

    /// Encryption side, used only by the test suite to cross-check `open`.
    #[cfg(test)]
    pub(super) fn seal(key: &[u8; 16], iv: &[u8; 12], aad: &[u8], plaintext: &[u8]) -> (Vec<u8>, [u8; AES_BLOCK]) {
        let mut j0 = [0u8; AES_BLOCK];
        j0[..GCM_IV_BYTES].copy_from_slice(iv);
        j0[AES_BLOCK - 1] = 1;

        let mut counter = j0;
        increment_counter(&mut counter);
        let mut ciphertext = Vec::with_capacity(plaintext.len());
        for chunk in plaintext.chunks(AES_BLOCK) {
            let keystream = aes128_encrypt_block(key, &counter);
            increment_counter(&mut counter);
            for (index, byte) in chunk.iter().enumerate() {
                ciphertext.push(byte ^ keystream[index]);
            }
        }
        let hash_key = aes128_encrypt_block(key, &[0u8; AES_BLOCK]);
        let mut tag = ghash(&hash_key, aad, &ciphertext);
        let mask = aes128_encrypt_block(key, &j0);
        for index in 0..AES_BLOCK { tag[index] ^= mask[index]; }
        (ciphertext, tag)
    }

    fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
        if a.len() != b.len() { return false; }
        let mut diff = 0u8;
        for (left, right) in a.iter().zip(b.iter()) { diff |= left ^ right; }
        diff == 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex_decode(raw: &str) -> Vec<u8> {
        (0..raw.len()).step_by(2)
            .map(|index| u8::from_str_radix(&raw[index..index + 2], 16).unwrap())
            .collect()
    }

    fn hex_encode(bytes: &[u8]) -> String {
        bytes.iter().map(|byte| format!("{byte:02x}")).collect()
    }

    #[test]
    fn aes128_block_matches_fips197_c1() {
        let key = hex_decode("000102030405060708090a0b0c0d0e0f");
        let plaintext = hex_decode("00112233445566778899aabbccddeeff");
        let ciphertext = hex_decode("69c4e0d86a7b0430d8cdb78070b4c55a");
        let mut key_bytes = [0u8; 16];
        let mut plain_bytes = [0u8; 16];
        key_bytes.copy_from_slice(&key);
        plain_bytes.copy_from_slice(&plaintext);
        let out = aes128gcm::aes128_encrypt_block(&key_bytes, &plain_bytes);
        assert_eq!(hex_encode(&out), hex_encode(&ciphertext));
    }

    #[test]
    fn gcm_roundtrip_matches_nist_vectors() {
        // GCM specification test case 2 (zero key/IV) plus the feffe992 key
        // vectors with and without additional authenticated data; ciphertexts
        // and tags cross-checked against a reference AES-GCM implementation.
        let cases: [(&str, &str, &str, &str, &str, &str); 3] = [
            (
                "00000000000000000000000000000000",
                "000000000000000000000000",
                "00000000000000000000000000000000",
                "0388dace60b6a392f328c2b971b2fe78",
                "",
                "ab6e47d42cec13bdf53a67b21257bddf",
            ),
            (
                "feffe9928665731c6d6a8f9467308308",
                "cafebabefacedbaddecaf888",
                "d9313225f88406e5a55909d5ea614196a5f7bd7e0e2b07f4cb56e5d1544ed173",
                "42831ec2217774244b7221a7c144b390c0fa3502371d54ced0dbabcff7d3fa2f",
                "",
                "791dca968530ccb7bf78928c0a79c9cd",
            ),
            (
                "feffe9928665731c6d6a8f9467308308",
                "cafebabefacedbaddecaf888",
                "d9313225f88406e5a55909d5ea614196a5f7bd7e0e2b07f4cb56e5d1544ed173",
                "42831ec2217774244b7221a7c144b390c0fa3502371d54ced0dbabcff7d3fa2f",
                "feedfacedeadbeeffeedfacedeadbeefabaddad2",
                "ff1be09a3459726cc67f176e3fde1689",
            ),
        ];
        for (key_hex, iv_hex, plain_hex, cipher_hex, aad_hex, tag_hex) in cases {
            let mut key = [0u8; 16];
            key.copy_from_slice(&hex_decode(key_hex));
            let mut iv = [0u8; 12];
            iv.copy_from_slice(&hex_decode(iv_hex));
            let plaintext = hex_decode(plain_hex);
            let expected_cipher = hex_decode(cipher_hex);
            let aad = hex_decode(aad_hex);
            let expected_tag = hex_decode(tag_hex);

            let (cipher, tag) = aes128gcm::seal(&key, &iv, &aad, &plaintext);
            assert_eq!(hex_encode(&cipher), hex_encode(&expected_cipher), "ciphertext {key_hex}");
            assert_eq!(hex_encode(&tag), hex_encode(&expected_tag), "tag {key_hex}");

            let opened = aes128gcm::open(&key, &iv, &aad, &cipher, &tag).expect("open must succeed");
            assert_eq!(opened, plaintext);
        }
    }

    #[test]
    fn gcm_rejects_corrupted_tag() {
        let key = [7u8; 16];
        let iv = [0x6b; 12];
        let (cipher, mut tag) = aes128gcm::seal(&key, &iv, &[], b"hello happ");
        tag[0] ^= 0x01;
        assert!(aes128gcm::open(&key, &iv, &[], &cipher, &tag).is_err());
    }

    #[test]
    fn body_key_name_requires_known_key() {
        assert_eq!(happ_body_key_name("https://sub.example/token123?key=key01"), Some("key01"));
        assert_eq!(happ_body_key_name("https://sub.example/x?KEY=key07"), Some("key07"));
        assert_eq!(happ_body_key_name("https://sub.example/x?key=key99"), None);
        assert_eq!(happ_body_key_name("https://sub.example/x"), None);
    }

    #[test]
    fn flexible_base64_accepts_urlsafe_and_padding_variants() {
        let bytes = b"happ subscription payload!";
        let standard = general_purpose::STANDARD.encode(bytes);
        let urlsafe_no_pad = general_purpose::URL_SAFE_NO_PAD.encode(bytes);
        assert_eq!(base64_decode_flexible(&standard).unwrap(), bytes);
        assert_eq!(base64_decode_flexible(&urlsafe_no_pad).unwrap(), bytes);
        assert!(base64_decode_flexible("not base64!!!").is_err());
    }

    #[test]
    fn apply_body_decryption_handles_keyed_and_plain_urls() {
        let key = happ_body_keys()["key01"];
        let iv = HAPP_IV;
        let (cipher, tag) = aes128gcm::seal(&key, &iv, &[], b"vless://uuid@example.com:443#Node");
        let body = general_purpose::STANDARD.encode(&cipher);
        let tag_text = general_purpose::STANDARD.encode(tag);

        let mut headers = HeaderMap::new();
        headers.insert("Encrypt-Tag", tag_text.parse().unwrap());
        let decrypted = apply_body_decryption("https://sub.example/s?key=key01", &body, &headers).unwrap();
        assert_eq!(decrypted, "vless://uuid@example.com:443#Node");

        // Without the header the body passes through unchanged.
        let passthrough = apply_body_decryption("https://sub.example/s?key=key01", &body, &HeaderMap::new()).unwrap();
        assert_eq!(passthrough, body);

        // Without the key parameter nothing is decrypted.
        let plain = apply_body_decryption("https://sub.example/s", &body, &headers).unwrap();
        assert_eq!(plain, body);

        // A wrong tag must fail loudly instead of yielding garbage.
        let mut broken = headers.clone();
        broken.insert("Encrypt-Tag", general_purpose::STANDARD.encode([0u8; 16]).parse().unwrap());
        assert!(apply_body_decryption("https://sub.example/s?key=key01", &body, &broken).is_err());
    }

    #[test]
    fn unwrap_add_link_supports_plain_and_encoded_payloads() {
        assert_eq!(
            unwrap_add_link("happ://add/https://sub.example/token"),
            Some("https://sub.example/token".to_string())
        );
        assert_eq!(
            unwrap_add_link("HAPP://ADD/https%3A%2F%2Fsub.example%2Ftoken"),
            Some("https://sub.example/token".to_string())
        );
        let encoded = general_purpose::URL_SAFE_NO_PAD.encode(b"https://sub.example/token");
        assert_eq!(unwrap_add_link(&format!("happ://add/{encoded}")), Some("https://sub.example/token".to_string()));
        assert_eq!(unwrap_add_link("https://sub.example/token"), None);
        assert_eq!(unwrap_add_link("happ://add/"), None);
        // crypt links are not unwrapped here; they are rejected with a clear error.
        assert_eq!(unwrap_add_link("happ://crypt5/AAAA"), None);
    }

    /// Manual cross-implementation check: encrypt a sample with a reference
    /// AES-GCM implementation using the real Happ key/IV parameters and decode
    /// it with this module. ZDTD_HAPP_ENCRYPTED_SAMPLE must point at a file
    /// with two lines: base64 body, then base64 tag. Without the variable the
    /// test is a no-op.
    #[test]
    fn real_params_decryption_when_env_provided() {
        let Ok(path) = std::env::var("ZDTD_HAPP_ENCRYPTED_SAMPLE") else { return; };
        let Ok(sample) = std::fs::read_to_string(path) else { panic!("cannot read ZDTD_HAPP_ENCRYPTED_SAMPLE"); };
        let mut lines = sample.lines().map(str::trim).filter(|line| !line.is_empty());
        let body_b64 = lines.next().expect("sample body line");
        let tag_b64 = lines.next().expect("sample tag line");
        let key = lines.next().expect("sample key line");
        let plaintext = decrypt_subscription_body(body_b64, tag_b64, &key).expect("sample must decrypt");
        assert!(!plaintext.is_empty());
        eprintln!("decrypted {} bytes", plaintext.len());
    }
}
