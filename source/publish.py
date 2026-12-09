#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 APK 传到 TOS 并生成预签名下载链接（自更新分发用）"""
import os, sys, hashlib, datetime, tos

ENV_PATH = "/home/user/Doubao/chats/209744810426882/.build/tos-backup/.env"
APK = "/home/user/Doubao/chats/38457428159784706/lcdc-agent/lcdc-agent.apk"
PREFIX = "app"


def load_env():
    env = {}
    with open(ENV_PATH, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and "=" in line and not line.startswith("#"):
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip().strip('"')
    return env


def md5(path):
    h = hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ver = sys.argv[1] if len(sys.argv) > 1 else datetime.datetime.now().strftime("%m%d%H%M")
    env = load_env()
    client = tos.TosClientV2(env["VOLC_ACCESSKEY_ID"], env["VOLC_SECRET_ACCESS_KEY"],
                             env["TOS_ENDPOINT"], env["TOS_REGION"])
    bucket = env["TOS_BUCKET"]
    for key in [f"{PREFIX}/lcdc-agent-{ver}.bin", f"{PREFIX}/lcdc-agent-latest.bin"]:
        client.put_object_from_file(bucket, key, APK, meta={"Content-Type": "application/octet-stream"})
        print("上传", key, os.path.getsize(APK), "B")
    sign = client.pre_signed_url(tos.HttpMethodType.Http_Method_Get, bucket,
                                f"{PREFIX}/lcdc-agent-{ver}.bin", 604800)
    print("MD5", md5(APK))
    print("URL", sign.signed_url)
    with open("/home/user/Doubao/chats/38457428159784706/lcdc-agent/last_url.txt", "w", encoding="utf-8") as f:
        f.write(sign.signed_url)


if __name__ == "__main__":
    main()
