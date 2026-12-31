#!/usr/bin/env python3
"""创建审计归档桶 basira-audit-archive（开启对象锁定），并检查锁定是否生效。

用法：S3_ENDPOINT=http://<地址>:8333 S3_ADMIN_AK=... S3_ADMIN_SK=... python3 -I s3-archive-bucket.py
（管理员账号在 Secret basira-infra/s3-auth 的 ADMIN_ACCESS_KEY / ADMIN_SECRET_KEY）
输出 LOCK_OK 表示对象带合规模式的保留设置；LOCK_UNSUPPORTED 时审计服务需设置 AUDIT_ARCHIVE_OBJECT_LOCK=false。
"""
import datetime, hashlib, hmac, os, urllib.error, urllib.parse, urllib.request

EP = os.environ["S3_ENDPOINT"].rstrip("/")
HOST = urllib.parse.urlparse(EP).netloc
AK, SK = os.environ["S3_ADMIN_AK"], os.environ["S3_ADMIN_SK"]
REGION = "us-east-1"
BUCKET = os.environ.get("BUCKET", "basira-audit-archive")


def _k(key, msg):
    return hmac.new(key, msg.encode(), hashlib.sha256).digest()


def call(method, path, body=b"", headers=None, query=""):
    headers = {k.lower(): v for k, v in (headers or {}).items()}
    now = datetime.datetime.now(datetime.timezone.utc)
    amz, day = now.strftime("%Y%m%dT%H%M%SZ"), now.strftime("%Y%m%d")
    payload = hashlib.sha256(body).hexdigest()
    headers.update({"host": HOST, "x-amz-date": amz, "x-amz-content-sha256": payload})
    if body and any(h.startswith("x-amz-object-lock") for h in headers) or query == "object-lock":
        import base64
        headers["content-md5"] = base64.b64encode(hashlib.md5(body).digest()).decode()
    names = sorted(headers)
    canon = "\n".join([method, urllib.parse.quote(path), query + ("=" if query and "=" not in query else ""),
                       "".join(f"{n}:{headers[n].strip()}\n" for n in names), ";".join(names), payload])
    scope = f"{day}/{REGION}/s3/aws4_request"
    sts = "\n".join(["AWS4-HMAC-SHA256", amz, scope, hashlib.sha256(canon.encode()).hexdigest()])
    key = _k(_k(_k(_k(("AWS4" + SK).encode(), day), REGION), "s3"), "aws4_request")
    sig = hmac.new(key, sts.encode(), hashlib.sha256).hexdigest()
    headers["authorization"] = (f"AWS4-HMAC-SHA256 Credential={AK}/{scope}, SignedHeaders={';'.join(names)}, "
                                f"Signature={sig}")
    url = EP + urllib.parse.quote(path) + (("?" + query) if query else "")
    req = urllib.request.Request(url, data=body if method in ("PUT", "POST") else None, method=method,
                                 headers={k: v for k, v in headers.items() if k != "host"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()[:300]


st, body = call("PUT", f"/{BUCKET}", headers={"x-amz-bucket-object-lock-enabled": "true"})
print("create", st, body[:120])
until = (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(minutes=2)).strftime("%Y-%m-%dT%H:%M:%SZ")
st, body = call("PUT", f"/{BUCKET}/_lockcheck/probe.txt", b"probe",
                {"x-amz-object-lock-mode": "COMPLIANCE", "x-amz-object-lock-retain-until-date": until,
                 "content-type": "text/plain"})
print("put", st, body[:120])
st, body = call("GET", f"/{BUCKET}/_lockcheck/probe.txt", query="retention")
print("retention", st, body[:200])
# 版本化的桶中，不带版本号的删除只加删除标记；锁定保护的是对象版本，所以按保留设置判断
print("LOCK_OK" if st == 200 and b"COMPLIANCE" in body else "LOCK_UNSUPPORTED")
