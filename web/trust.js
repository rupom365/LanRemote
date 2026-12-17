import { api } from './api.js';
import { createSecret, publicKey, sign, fingerprint } from './trust-crypto.js';

// One identity per browser profile and PC origin. Serialize creation across tabs.
function identity(create) {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open('lanremote-identity', 1);
    request.onupgradeneeded = () => request.result.createObjectStore('keys');
    request.onerror = () => reject(request.error);
    request.onsuccess = () => {
      const db = request.result;
      const tx = db.transaction('keys', create ? 'readwrite' : 'readonly');
      const keys = tx.objectStore('keys');
      const read = keys.get('device');
      let secret;
      read.onsuccess = () => {
        secret = read.result;
        if (!secret && create) {
          secret = createSecret();
          keys.add(secret, 'device');
        }
      };
      tx.oncomplete = () => { db.close(); resolve(secret); };
      tx.onabort = () => { db.close(); reject(tx.error); };
    };
  });
}

export function isMeshOrigin() {
  return /^100\.(9[6-9]|10[0-9]|11[01])\./.test(location.hostname);
}

export async function deviceLogin(pair = false) {
  if (/LanRemoteAndroid/.test(navigator.userAgent)) return false;
  const secret = await identity(pair);
  if (!secret) return false;
  const key = publicKey(secret);
  const send = data => api('/api/trust', 'POST', { pair, key, ...data });
  const { nonce } = await send({ action: 'challenge' });
  if (!/^[0-9a-f]{32}$/.test(nonce)) throw new Error('Invalid challenge');
  const mesh = isMeshOrigin();
  const purpose = pair ? (mesh ? 'mesh-pair' : 'pair') : (mesh ? 'mesh' : 'login');
  const signature = sign(secret, 'LanRemote-v1|' + purpose + '|' + nonce + '|' + key);
  const result = await send({ action: 'prove', signature, nonce, name: 'Browser on ' + navigator.platform });
  return pair && result.pending ? fingerprint(key) : result.ok === true;
}
