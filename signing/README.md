# Release 签名说明

发布版 APK 使用独立 RSA 4096 位密钥签名（非 debug 密钥）。

| 项目 | 值 |
| --- | --- |
| Keystore 类型 | PKCS12 |
| Key alias | `ndkcompiler` |
| 有效期 | 10000 天 |
| 证书 SHA-256 | `56:F1:B7:0D:BF:E1:4B:C7:CE:F3:BA:A4:B4:2A:8B:03:3F:18:75:EF:3B:FB:AE:2F:59:CA:6E:E0:75:8F:F3:47` |
| 公钥证书 | [`ndkcompiler-release-cert.pem`](ndkcompiler-release-cert.pem) |

## GitHub Actions

`.github/workflows/release.yml` 在推送 `v*` 标签或手动触发时构建签名 APK 并发布 GitHub Release。
需要在仓库 Secrets 中配置：

- `RELEASE_KEYSTORE_BASE64`：`release.jks` 的 Base64 内容
- `RELEASE_STORE_PASSWORD`：keystore 密码
- `RELEASE_KEY_ALIAS`：`ndkcompiler`
- `RELEASE_KEY_PASSWORD`：key 密码

## 本地构建

复制 `keystore.properties.example` 为 `keystore.properties`（已加入 `.gitignore`），填入
keystore 绝对路径和密码；或设置同名环境变量 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、
`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`。然后执行：

```bash
./gradlew assembleRelease
```

未配置正式签名时会回退到 debug 签名，仅用于本地调试。
