# GlassDesk

把安卓手机 + AR 眼镜变成「眼镜是大屏桌面、手机是触控板遥控器」的一个个人小工具：
插上眼镜，眼镜上出现一块桌面（启动器、任务栏、通知横幅、眼镜窗口）；拔掉眼镜，手机原样回来。
完整的产品定义见 [PRODUCT.md](PRODUCT.md)，真机验收清单见 [ACCEPTANCE.md](ACCEPTANCE.md)。

## 适用范围

- 只在 **一加 13 + ColorOS 16 + XREAL 1 Pro+** 这一套上测过。很多做法依赖 ColorOS 的具体行为
  （窗口模式、投屏确认框、后台冻结），换机型、换系统版本大概率要改。
- 这是个人业余项目，和 XREAL、OPPO / 一加没有任何关系，也没有得到它们的认可或支持。
- 工作模式里的默认 App 清单（飞书、Slack、Linear、企业 VPN 等）只是作者自己的工作流示例，
  没装的会自动跳过；清单可以在 prefs `work_apps` 里改。

## 构建

不用 Gradle，`./build.sh` 直接调 aapt2 → javac → d8 → apksigner，Mac 和 Windows（Git Bash）都能跑。
需要 JDK 17+ 和 Android SDK（build-tools + platforms/android-36），路径用环境变量指定，
见 `build.sh` 文件头（`ANDROID_HOME` / `JAVA_HOME` / `GLASSDESK_TOOLS` / `GLASSDESK_SERIAL`）。

```sh
./build.sh            # 只出包：out/glassdesk.apk
./build.sh install    # 出包并装到手机
```

调试签名钥匙在第一次构建时生成到 `$HOME/.glassdesk-debug.keystore`，不在仓库里。

## 安全提示（增强模式）

增强模式要手机打开 **adb tcpip 5555**（`tools/enhance.sh`），GlassDesk 再连本机 127.0.0.1:5555 跑修窗口的命令。
这个端口不只对本机开放：**同一个 Wi-Fi 下的其他设备也能连上来请求调试授权**。
手机上弹出「允许 USB 调试吗？」时，只对你认识的电脑点允许；在公共 Wi-Fi 上建议不开增强模式，
或者用完后在开发者选项里关掉无线调试 / 重启手机让端口关上。

## 许可证

[MIT](LICENSE)
