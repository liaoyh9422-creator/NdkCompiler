# Release 签名说明

发布版 APK 使用独立 RSA 4096 位密钥签名（非 debug 密钥）。签名材料已随仓库提交，GitHub Actions 直接使用同一套签名配置构建，保证后续版本签名一致。

| 项目 | 值 |
| --- | --- |
| Keystore 文件 | [`signing/ndkcompiler-release.jks`](ndkcompiler-release.jks) |
| 签名配置 | [`keystore.properties`](../keystore.properties) |
| Keystore 类型 | PKCS12 |
| Key alias | `ndkcompiler` |
| 有效期 | 10000 天 |
| 证书 SHA-256 | `56:F1:B7:0D:BF:E1:4B:C7:CE:F3:BA:A4:B4:2A:8B:03:3F:18:75:EF:3B:FB:AE:2F:59:CA:6E:E0:75:8F:F3:47` |
| 公钥证书 | [`ndkcompiler-release-cert.pem`](ndkcompiler-release-cert.pem) |

## GitHub Actions

`.github/workflows/release.yml` 在推送 `v*` 标签或手动触发时，直接读取仓库内的 `keystore.properties` 与
`signing/ndkcompiler-release.jks` 构建签名 APK，用 `apksigner` 验签后创建 GitHub Release。

## 本地构建

直接执行即可使用仓库内签名配置：

```bash
./gradlew assembleRelease
```

也可以通过环境变量覆盖：`RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`。
未配置正式签名时会回退到 debug 签名。
