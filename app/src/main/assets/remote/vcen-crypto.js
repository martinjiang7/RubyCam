/**
 * Pure-JS PBKDF2-HMAC-SHA256 + AES-256-GCM for VoiceCamera VCEN v1.
 * Used when crypto.subtle is unavailable (LAN HTTP is not a secure context).
 * MIT — derived from mario-ciava/AES (cipher.mjs) primitives.
 */
(function (global) {
  'use strict';

  var SBOX = new Uint8Array([
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
  ]);
  var INV_SBOX = new Uint8Array(256);
  for (var si = 0; si < 256; si++) INV_SBOX[SBOX[si]] = si;

  var RCON = [0x01,0x02,0x04,0x08,0x10,0x20,0x40,0x80,0x1b,0x36];

  function concatBytes(a, b) {
    var out = new Uint8Array(a.length + b.length);
    out.set(a, 0);
    out.set(b, a.length);
    return out;
  }
  function xorBlock(a, b) {
    var out = new Uint8Array(16);
    for (var i = 0; i < 16; i++) out[i] = a[i] ^ b[i];
    return out;
  }
  function shiftRightOne(block) {
    var out = new Uint8Array(block.length);
    var carry = 0;
    for (var i = 0; i < block.length; i++) {
      var byte = block[i];
      out[i] = ((byte >>> 1) | (carry << 7)) & 0xff;
      carry = byte & 1;
    }
    return out;
  }
  function encodeLengthBlock(aBits, cBits) {
    var out = new Uint8Array(16);
    var view = new DataView(out.buffer);
    view.setUint32(0, Math.floor(aBits / 0x100000000));
    view.setUint32(4, aBits >>> 0);
    view.setUint32(8, Math.floor(cBits / 0x100000000));
    view.setUint32(12, cBits >>> 0);
    return out;
  }
  function gcmMultiply(X, Y) {
    var Z = new Uint8Array(16);
    var V = new Uint8Array(Y);
    for (var i = 0; i < 128; i++) {
      var xi = (X[i >>> 3] >>> (7 - (i & 7))) & 1;
      if (xi) Z = xorBlock(Z, V);
      var lsb = V[15] & 1;
      V = shiftRightOne(V);
      if (lsb) V[0] ^= 0xe1;
    }
    return Z;
  }
  function processBlocks(data) {
    if (data.length === 0) return [];
    var blocks = [];
    for (var i = 0; i < data.length; i += 16) {
      var chunk = data.subarray(i, i + 16);
      if (chunk.length === 16) blocks.push(new Uint8Array(chunk));
      else {
        var pad = new Uint8Array(16);
        pad.set(chunk, 0);
        blocks.push(pad);
      }
    }
    return blocks;
  }
  function ghash(H, A, C) {
    var X = new Uint8Array(16);
    var blocksA = processBlocks(A);
    for (var ai = 0; ai < blocksA.length; ai++) X = gcmMultiply(xorBlock(X, blocksA[ai]), H);
    var blocksC = processBlocks(C);
    for (var ci = 0; ci < blocksC.length; ci++) X = gcmMultiply(xorBlock(X, blocksC[ci]), H);
    var lenBlock = encodeLengthBlock(A.length * 8, C.length * 8);
    return gcmMultiply(xorBlock(X, lenBlock), H);
  }
  function buildJ0(H, ivBytes) {
    if (ivBytes.length === 12) {
      var J0 = new Uint8Array(16);
      J0.set(ivBytes, 0);
      J0[15] = 1;
      return J0;
    }
    return ghash(H, new Uint8Array(0), ivBytes);
  }
  function inc32InPlace(block) {
    for (var i = 15; i >= 12; i--) {
      block[i] = (block[i] + 1) & 0xff;
      if (block[i] !== 0) return block;
    }
    return block;
  }

  var K256 = new Uint32Array([
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
  ]);
  function rotr32(x, n) {
    return ((x >>> n) | (x << (32 - n))) >>> 0;
  }
  function sha256(msgBytes) {
    var h0=0x6a09e667,h1=0xbb67ae85,h2=0x3c6ef372,h3=0xa54ff53a,h4=0x510e527f,h5=0x9b05688c,h6=0x1f83d9ab,h7=0x5be0cd19;
    var ml = msgBytes.length * 8;
    var withOne = new Uint8Array(msgBytes.length + 1);
    withOne.set(msgBytes);
    withOne[msgBytes.length] = 0x80;
    var k = (56 - (withOne.length % 64) + 64) % 64;
    var padded = new Uint8Array(withOne.length + k + 8);
    padded.set(withOne);
    var dv = new DataView(padded.buffer);
    dv.setUint32(padded.length - 8, Math.floor(ml / 0x100000000));
    dv.setUint32(padded.length - 4, ml >>> 0);
    var W = new Uint32Array(64);
    for (var i = 0; i < padded.length; i += 64) {
      for (var t = 0; t < 16; t++) {
        var j = i + t * 4;
        W[t] = (padded[j]<<24)|(padded[j+1]<<16)|(padded[j+2]<<8)|padded[j+3];
      }
      for (t = 16; t < 64; t++) {
        var s0 = (rotr32(W[t-15],7)^rotr32(W[t-15],18)^(W[t-15]>>>3))>>>0;
        var s1 = (rotr32(W[t-2],17)^rotr32(W[t-2],19)^(W[t-2]>>>10))>>>0;
        W[t] = (W[t-16]+s0+W[t-7]+s1)>>>0;
      }
      var a=h0,b=h1,c=h2,d=h3,e=h4,f=h5,g=h6,h=h7;
      for (t = 0; t < 64; t++) {
        var S1 = (rotr32(e,6)^rotr32(e,11)^rotr32(e,25))>>>0;
        var ch = (e&f)^(~e&g);
        var T1 = (h+S1+ch+K256[t]+W[t])>>>0;
        var S0 = (rotr32(a,2)^rotr32(a,13)^rotr32(a,22))>>>0;
        var maj = (a&b)^(a&c)^(b&c);
        var T2 = (S0+maj)>>>0;
        h=g;g=f;f=e;e=(d+T1)>>>0;d=c;c=b;b=a;a=(T1+T2)>>>0;
      }
      h0=(h0+a)>>>0;h1=(h1+b)>>>0;h2=(h2+c)>>>0;h3=(h3+d)>>>0;
      h4=(h4+e)>>>0;h5=(h5+f)>>>0;h6=(h6+g)>>>0;h7=(h7+h)>>>0;
    }
    var out = new Uint8Array(32);
    var dvOut = new DataView(out.buffer);
    dvOut.setUint32(0,h0);dvOut.setUint32(4,h1);dvOut.setUint32(8,h2);dvOut.setUint32(12,h3);
    dvOut.setUint32(16,h4);dvOut.setUint32(20,h5);dvOut.setUint32(24,h6);dvOut.setUint32(28,h7);
    return out;
  }
  function hmacSha256(keyBytes, dataBytes) {
    var blockSize = 64;
    var k = keyBytes;
    if (k.length > blockSize) k = sha256(k);
    if (k.length < blockSize) {
      var kk = new Uint8Array(blockSize);
      kk.set(k);
      k = kk;
    }
    var o = new Uint8Array(blockSize), ii = new Uint8Array(blockSize);
    for (var idx = 0; idx < blockSize; idx++) {
      o[idx] = 0x5c ^ k[idx];
      ii[idx] = 0x36 ^ k[idx];
    }
    return sha256(concatBytes(o, sha256(concatBytes(ii, dataBytes))));
  }
  function int32BE(n) {
    return new Uint8Array([(n>>>24)&0xff,(n>>>16)&0xff,(n>>>8)&0xff,n&0xff]);
  }
  function pbkdf2Sha256(passwordBytes, saltBytes, iterations, dkLen) {
    var hLen = 32;
    var l = Math.ceil(dkLen / hLen);
    var r = dkLen - (l - 1) * hLen;
    var DK = new Uint8Array(dkLen);
    for (var block = 1; block <= l; block++) {
      var U = hmacSha256(passwordBytes, concatBytes(saltBytes, int32BE(block)));
      var T = U.slice();
      for (var j = 2; j <= iterations; j++) {
        U = hmacSha256(passwordBytes, U);
        for (var k = 0; k < T.length; k++) T[k] ^= U[k];
      }
      var destPos = (block - 1) * hLen;
      var len = (block === l) ? r : hLen;
      DK.set(T.subarray(0, len), destPos);
    }
    return DK;
  }
  function pbkdf2Sha256Async(passwordBytes, saltBytes, iterations, dkLen) {
    return new Promise(function (resolve, reject) {
      try {
        var hLen = 32;
        var l = Math.ceil(dkLen / hLen);
        var r = dkLen - (l - 1) * hLen;
        var DK = new Uint8Array(dkLen);
        var block = 1;
        function nextBlock() {
          if (block > l) {
            resolve(DK);
            return;
          }
          var U = hmacSha256(passwordBytes, concatBytes(saltBytes, int32BE(block)));
          var T = U.slice();
          var j = 2;
          var tick = 0;
          function inner() {
            var batch = 500;
            while (j <= iterations && batch-- > 0) {
              U = hmacSha256(passwordBytes, U);
              for (var k = 0; k < T.length; k++) T[k] ^= U[k];
              j++;
            }
            if (j <= iterations) {
              setTimeout(inner, 0);
            } else {
              var destPos = (block - 1) * hLen;
              var len = (block === l) ? r : hLen;
              DK.set(T.subarray(0, len), destPos);
              block++;
              setTimeout(nextBlock, 0);
            }
          }
          inner();
        }
        nextBlock();
      } catch (e) {
        reject(e);
      }
    });
  }

  function rotWord(w) { return ((w << 8) | (w >>> 24)) >>> 0; }
  function subWord(w) {
    return ((SBOX[(w>>>24)&0xff]<<24)|(SBOX[(w>>>16)&0xff]<<16)|(SBOX[(w>>>8)&0xff]<<8)|SBOX[w&0xff])>>>0;
  }
  function keyExpansion(keyBytes) {
    var Nk = keyBytes.length / 4;
    var Nr = Nk + 6;
    var w = new Uint32Array(4 * (Nr + 1));
    var i;
    for (i = 0; i < Nk; i++) {
      w[i] = (keyBytes[4*i]<<24)|(keyBytes[4*i+1]<<16)|(keyBytes[4*i+2]<<8)|keyBytes[4*i+3];
    }
    for (i = Nk; i < 4 * (Nr + 1); i++) {
      var temp = w[i - 1];
      if (i % Nk === 0) temp = (subWord(rotWord(temp)) ^ (RCON[i/Nk - 1] << 24)) >>> 0;
      else if (Nk > 6 && i % Nk === 4) temp = subWord(temp);
      w[i] = (w[i - Nk] ^ temp) >>> 0;
    }
    return { w: w, Nr: Nr };
  }
  function addRoundKey(state, w, round) {
    for (var c = 0; c < 4; c++) {
      var word = w[round * 4 + c];
      state[4*c] ^= (word>>>24)&0xff;
      state[4*c+1] ^= (word>>>16)&0xff;
      state[4*c+2] ^= (word>>>8)&0xff;
      state[4*c+3] ^= word&0xff;
    }
  }
  function shiftRows(s) {
    var t = s.slice();
    s[1]=t[5];s[5]=t[9];s[9]=t[13];s[13]=t[1];
    s[2]=t[10];s[6]=t[14];s[10]=t[2];s[14]=t[6];
    s[3]=t[15];s[7]=t[3];s[11]=t[7];s[15]=t[11];
  }
  function invShiftRows(s) {
    var t2 = s.slice();
    s[1]=t2[13];s[5]=t2[1];s[9]=t2[5];s[13]=t2[9];
    s[2]=t2[10];s[6]=t2[14];s[10]=t2[2];s[14]=t2[6];
    s[3]=t2[7];s[7]=t2[11];s[11]=t2[15];s[15]=t2[3];
  }
  function xtime(x) { return ((x&0x80)?(((x<<1)^0x1b)&0xff):((x<<1)&0xff)); }
  function gfMul(a,b) {
    var res=0,aa=a,bb=b;
    while(bb){if(bb&1)res^=aa;aa=xtime(aa);bb>>>=1;}
    return res&0xff;
  }
  function mixColumns(s) {
    for (var c=0;c<4;c++){
      var i=4*c,a0=s[i],a1=s[i+1],a2=s[i+2],a3=s[i+3];
      s[i]=(gfMul(a0,2)^gfMul(a1,3)^a2^a3)&0xff;
      s[i+1]=(a0^gfMul(a1,2)^gfMul(a2,3)^a3)&0xff;
      s[i+2]=(a0^a1^gfMul(a2,2)^gfMul(a3,3))&0xff;
      s[i+3]=(gfMul(a0,3)^a1^a2^gfMul(a3,2))&0xff;
    }
  }
  function invMixColumns(s) {
    var c, i, a0, a1, a2, a3, round, bi;
    for (c=0;c<4;c++){
      i=4*c;a0=s[i];a1=s[i+1];a2=s[i+2];a3=s[i+3];
      s[i]=(gfMul(a0,14)^gfMul(a1,11)^gfMul(a2,13)^gfMul(a3,9))&0xff;
      s[i+1]=(gfMul(a0,9)^gfMul(a1,14)^gfMul(a2,11)^gfMul(a3,13))&0xff;
      s[i+2]=(gfMul(a0,13)^gfMul(a1,9)^gfMul(a2,14)^gfMul(a3,11))&0xff;
      s[i+3]=(gfMul(a0,11)^gfMul(a1,13)^gfMul(a2,9)^gfMul(a3,14))&0xff;
    }
  }
  function subBytes(state){for(var si2=0;si2<16;si2++)state[si2]=SBOX[state[si2]];}
  function invSubBytes(state){for(var si3=0;si3<16;si3++)state[si3]=INV_SBOX[state[si3]];}
  function encryptBlock(in16,w,Nr){
    var s=new Uint8Array(in16);
    addRoundKey(s,w,0);
    for(var round=1;round<Nr;round++){subBytes(s);shiftRows(s);mixColumns(s);addRoundKey(s,w,round);}
    subBytes(s);shiftRows(s);addRoundKey(s,w,Nr);
    return s;
  }
  function decryptBlock(in16,w,Nr){
    var s2=new Uint8Array(in16);
    addRoundKey(s2,w,Nr);
    invShiftRows(s2);invSubBytes(s2);
    for(round=Nr-1;round>=1;round--){
      addRoundKey(s2,w,round);invMixColumns(s2);invShiftRows(s2);invSubBytes(s2);
    }
    addRoundKey(s2,w,0);
    return s2;
  }
  function decryptGcmRaw(keyBytes, ivBytes, ctWithTag) {
    if (ctWithTag.length < 16) throw new Error('ciphertext too short');
    var tag = ctWithTag.subarray(ctWithTag.length - 16);
    var cipher = ctWithTag.subarray(0, ctWithTag.length - 16);
    var exp = keyExpansion(keyBytes);
    var w = exp.w, Nr = exp.Nr, off, chunkLen, bi, diff, ti;
    var H = encryptBlock(new Uint8Array(16), w, Nr);
    var J0 = buildJ0(H, ivBytes);
    var counter = new Uint8Array(J0);
    inc32InPlace(counter);
    var plain = new Uint8Array(cipher.length);
    for (off = 0; off < cipher.length; off += 16) {
      var keystream = encryptBlock(counter, w, Nr);
      chunkLen = Math.min(16, cipher.length - off);
      for (bi = 0; bi < chunkLen; bi++) plain[off + bi] = cipher[off + bi] ^ keystream[bi];
      inc32InPlace(counter);
    }
    var expectedTagInput = ghash(H, new Uint8Array(0), cipher);
    var tagBlock = encryptBlock(J0, w, Nr);
    var expectedTag = xorBlock(tagBlock, expectedTagInput);
    diff = 0;
    for (ti = 0; ti < 16; ti++) diff |= tag[ti] ^ expectedTag[ti];
    if (diff !== 0) throw new Error('GCM authentication failed');
    return plain;
  }

  function hasSubtle() {
    return !!(global.isSecureContext && global.crypto && global.crypto.subtle);
  }

  function deriveKeySubtle(pin, salt, iterations) {
    var enc = new TextEncoder();
    return global.crypto.subtle.importKey('raw', enc.encode(pin), { name: 'PBKDF2' }, false, ['deriveKey'])
      .then(function (base) {
        return global.crypto.subtle.deriveKey(
          { name: 'PBKDF2', salt: salt, iterations: iterations, hash: 'SHA-256' },
          base,
          { name: 'AES-GCM', length: 256 },
          false,
          ['decrypt']
        );
      });
  }

  function deriveKey(pin, salt, iterations) {
    if (hasSubtle()) return deriveKeySubtle(pin, salt, iterations);
    var enc = new TextEncoder();
    return pbkdf2Sha256Async(enc.encode(pin), salt, iterations, 32).then(function (raw) {
      return { type: 'raw', bytes: raw };
    });
  }

  function decryptGcm(key, nonce, ctWithTag) {
    if (key && key.type === 'raw') {
      return Promise.resolve(decryptGcmRaw(key.bytes, nonce, ctWithTag));
    }
    return global.crypto.subtle.decrypt({ name: 'AES-GCM', iv: nonce, tagLength: 128 }, key, ctWithTag)
      .then(function (buf) { return new Uint8Array(buf); });
  }

  global.VcCrypto = {
    hasSubtle: hasSubtle,
    deriveKey: deriveKey,
    decryptGcm: decryptGcm
  };
})(typeof window !== 'undefined' ? window : self);
