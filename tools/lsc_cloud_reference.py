#!/usr/bin/env python3
"""Reference implementation of the reverse-engineered LSC Smart Connect 2.0.7 cloud protocol.

This is the evidence/proof-of-concept client recovered from the APK (signing, request/response
AES-GCM encryption, password login and account-free guest registration). The shipping Linux CLI
(`linux/re_lsc.py`) controls lights locally over the LAN and does not need any of this at runtime.

Verified live against https://a1.tuyaeu.com/api.json on 2026-12-19:
  * smartlife.m.user.username.token.get  -> success (RSA key + token)
  * smartlife.m.user.email.password.login with a dummy password -> USER_PASSWD_WRONG
  * smartlife.m.user.guest.register      -> success (sid, ecode, uid, EU domain)
  * smartlife.m.location.list / m.life.home.space.add / m.life.my.group.device.list -> success

Vendor constants extracted from the public LSC APK are retained for interoperability research.
AI-assisted code; see NOTICE.md in the repository root for disclosure, credits, and licenses.
"""
import base64, gzip, hashlib, hmac, json, os, random, string, time, uuid, urllib.parse, requests
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

APP_VERSION = "2.0.7"
APP_KEY = "ufhnhpkh9np8t3rs9qda"
APP_SECRET = "4c93vt3cm87a4wdgwas8hgvnhcdtt8xy"
CERT_COLON = "28:23:66:B3:FD:B7:55:81:63:B8:FD:71:02:DA:3F:3E:F4:8D:E9:BC:66:06:93:FB:19:C7:8B:CF:5D:1A:3B:26"
EMBED_KEY = "qmcy7pp5kafkdgq8cp3n45eqcrpwu5ng"
K = f"com.lscsmartconnection.smart_{CERT_COLON}_{EMBED_KEY}_{APP_SECRET}"
CH_KEY = "8ab6879a"
TTID = f"sdk_international@{APP_KEY}"
ALLOW = ["a","v","lat","lon","lang","deviceId","appVersion","ttid","isH5","h5Token","os","clientId","postData","time","requestId","et","n4h5","sid","chKey","sp"]
HOSTS = {"eu": "https://a1.tuyaeu.com/api.json", "us": "https://a1-us.iotbing.com/api.json", "in": "https://a1-in.iotbing.com/api.json", "ru": "https://a1.iot334.com/api.json"}

def mobile_hash(s):
    m = hashlib.md5(s.encode()).hexdigest()
    return m[8:16] + m[0:8] + m[24:32] + m[16:24]

def sign_params(params):
    st = "||".join(f"{k}={mobile_hash(params[k]) if k=='postData' else params[k]}" for k in sorted(params) if k in ALLOW and params[k])
    return st, hmac.new(K.encode(), st.encode(), hashlib.sha256).hexdigest()

def enc_key(request_id, ecode=None):
    msg = K + (("_" + ecode) if ecode else "")
    return hmac.new(request_id.encode(), msg.encode(), hashlib.sha256).hexdigest()[:16].encode()

def enc_postdata(key, payload):
    data = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode()
    nonce = os.urandom(12)
    return base64.b64encode(nonce + AESGCM(key).encrypt(nonce, data, None)).decode()

def decrypt_result(key, result_b64):
    raw = base64.b64decode(result_b64)
    pt = AESGCM(key).decrypt(raw[:12], raw[12:], None)
    if pt[:2] == b"\x1f\x8b":
        pt = gzip.decompress(pt)
    return json.loads(pt)

class LscClient:
    def __init__(self, region="eu", device_id=None):
        self.region = region
        self.host = HOSTS[region]
        self.device_id = device_id or "".join(random.choice("0123456789abcdef") for _ in range(42))
        self.sid = None
        self.ecode = None
        self.s = requests.Session()
    def call(self, api, version="1.0", payload=None, session=False, raw=False):
        rid = str(uuid.uuid4())
        ts = str(int(time.time()))
        key = enc_key(rid, self.ecode if session else None)
        params = {
            "appVersion": APP_VERSION, "appRnVersion": "6.11", "channel": "oem",
            "deviceId": self.device_id, "chKey": CH_KEY, "osSystem": "16", "ttid": TTID,
            "et": "3", "nd": "1", "sdkVersion": "7.7.0", "platform": "sdk_gphone64_x86_64",
            "requestId": rid, "lang": "en_US", "a": api, "clientId": APP_KEY, "os": "Android",
            "timeZoneId": "UTC", "cp": "gzip", "v": version, "deviceCoreVersion": "7.7.0",
            "bizData": json.dumps({"brand": "google", "customDomainSupport": "1", "nd": "1", "sdkInt": "36"}, separators=(",", ":")),
            "time": ts,
        }
        if session and self.sid:
            params["sid"] = self.sid
        if payload is not None:
            params["postData"] = enc_postdata(key, payload)
        _, sig = sign_params(params)
        params["sign"] = sig
        headers = {"User-Agent": f"Thing-UA=APP/Android/{APP_VERSION}/SDK/7.7.0", "x-client-trace-id": rid, "Accept-Encoding": "gzip"}
        r = self.s.post(self.host, params=params, headers=headers, timeout=20)
        if raw:
            return r
        try:
            j = r.json()
        except Exception:
            raise RuntimeError(f"Non-JSON response {r.status_code}: {r.text[:300]}")
        if "result" not in j:
            return j
        try:
            dec = decrypt_result(key, j["result"])
        except Exception as e:
            return {"_decrypt_error": str(e), "_outer": j}
        # verify signature
        exp = hashlib.md5(f"result={j['result']}||t={j['t']}||{key.decode()}".encode()).hexdigest()
        if j.get("sign") and exp.lower() != j["sign"].lower():
            dec["_sign_mismatch"] = True
        return {"_outer_t": j.get("t"), "_decrypted": dec}
    def login(self, email, password, country_code):
        tk = self.call("smartlife.m.user.username.token.get", "2.0", {"countryCode": country_code, "isUid": False, "username": email})
        info = tk["_decrypted"]
        if not info.get("success"):
            raise RuntimeError(f"token.get failed: {info}")
        rr = info["result"]
        token, pub = rr["token"], int(rr["publicKey"])
        md5pw = hashlib.md5(password.encode()).hexdigest().encode()
        x = int.from_bytes(md5pw, "big")
        passwd = pow(x, 65537, pub).to_bytes(256, "big").hex()
        body = {"countryCode": country_code, "email": email, "ifencrypt": 1, "options": '{"group": 1,"mfaCode": ""}', "passwd": passwd, "token": token}
        lg = self.call("smartlife.m.user.email.password.login", "3.0", body)
        return lg

if __name__ == "__main__":
    c = LscClient("eu", device_id="e5a1220d600330e3c923ab006a012fff03eae2b43ed8")
    tk = c.call("smartlife.m.user.username.token.get", "2.0", {"countryCode": "1", "isUid": False, "username": "test@example.com"})
    print(json.dumps(tk, indent=2)[:600])
    for api, ver, payload in [("m.life.group.location.list","1.0",None),("m.life.group.location.list","2.0",None),("m.life.my.group.device.list","2.2",{"gid":1}),("m.life.location.get","3.4",{"gid":1})]:
        try:
            res = c.call(api, ver, payload, session=True)
            print(api, ver, json.dumps(res)[:500])
        except Exception as e:
            print(api, ver, "ERR", e)
