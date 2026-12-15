import { p256 } from '@noble/curves/nist.js';
import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js';

const utf8 = text => new TextEncoder().encode(text);
export const createSecret = () => bytesToHex(p256.keygen().secretKey);
export const publicKey = secret => bytesToHex(p256.getPublicKey(hexToBytes(secret), false).slice(1));
export const sign = (secret, message) => bytesToHex(p256.sign(utf8(message), hexToBytes(secret)));
export const fingerprint = key => bytesToHex(sha256(utf8(key))).slice(0, 12).toUpperCase().match(/..../g).join(' ');
