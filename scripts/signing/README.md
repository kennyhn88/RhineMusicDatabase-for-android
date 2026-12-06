# 调试签名钥匙（debug keystore）

`rmd4a-debug.keystore.b64` 是 Android 调试签名钥匙的 base64（单行，`base64 -w0` 生成），
CI 构建时用它还原出 keystore，给 APK 签名。别名 `rmd4a`，密码由仓库 Secrets
`RMD_DEBUG_STOREPASS` / `RMD_DEBUG_KEYPASS` 提供。

为什么放仓库里：这把钥匙之前存在 GitHub Secret 里，两次粘贴都损坏导致构建失败，
改从仓库文件还原才可靠。

注意：这只是**调试钥匙**，不是发布钥匙。它是公开的——任何人拿到它都能签一个
Android 会认作是本应用升级的 APK。实际风险很小：只有在用户主动安装来路不明的
APK 时才有影响。不要拿它签正式发布包；如需发布钥匙，另行生成并只存 Secret。
