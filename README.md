# 原相机 · PhotoTrace

一台「会写元数据」的 Android 相机。按下快门时，除了照片本身，还会把**拍摄时刻、GPS 坐标、方位角 / 俯仰 / 横滚、机型与镜头参数**完整写进成图的 EXIF 与 XMP，之后再怎么转发、压缩，这些信息都跟着图片走。

当前版本：**v1.0.0（versionCode 31）**，minSdk 29 / targetSdk 34，Kotlin + CameraX 1.4.2。

## 功能

- **四角水印**：时间、坐标、方位/俯仰/横滚，位置与缩放可调；水印只是画面上的呈现，元数据始终写入文件。
- **成图画幅**：默认 4:3，可切 16:9（按 4:3 画面居中裁切）。
- **前后摄切换 / 变焦**：按设备真实支持的焦段生成档位，支持双指缩放。
- **JPG / PNG**：JPG 写 EXIF + XMP；PNG 无 EXIF，完整元数据写进 iTXt(XMP) 块。
- **原图留存**：成图之外单独保留一份未改动原图，便于回溯。
- **档案**：应用内照片列表（按时间倒序），可查看单条元数据、删除、导出成图。
- **横竖屏无重建**：旋转只重排控件，不解绑相机，快门位置在横竖屏下固定。

## 元数据写入

系统的 `ExifInterface.saveAttributes()` 会丢字段（FocalLength、GPSTimeStamp 以及厂商私有 APP1），所以本项目自写了两块：

- `App1Writer.kt` —— 直接拼 APP1(Exif) 段写进 JPG，保留原有厂商块；
- `Xmp.kt` / `PngMeta.kt` —— 在 JPG 里插入 XMP APP1，在 PNG 里插入 iTXt(XMP)。

成图只有 jpg/png 两种文件，不再额外产生任何 JSON 侧车文件；应用内的档案索引存在应用私有空间，不落在相册目录。

## 界面

| 竖屏 | 横屏 |
| --- | --- |
| ![竖屏](docs/screenshots/portrait.png) | ![横屏](docs/screenshots/landscape.png) |

| 档案 |
| --- |
| ![档案](docs/screenshots/archive.png) |

## 构建

环境：JDK 17、Android SDK Platform 34、Build-Tools 34.0.0。

```bash
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

> 工程路径不要包含非 ASCII 字符，AGP 在含中文的路径下会直接报错。

## 目录

```
app/src/main/java/com/phototrace/app/
├── MainActivity.kt    # 界面、布局、拍摄流程、横竖屏处理
├── MetaCollector.kt   # 拍摄瞬间的元数据快照（GPS / 传感器 / CaptureResult）
├── App1Writer.kt      # 自写 APP1(Exif) 写入
├── Xmp.kt             # JPG 的 XMP APP1 注入
├── PngMeta.kt         # PNG 的 iTXt(XMP) 注入
├── Store.kt           # MediaStore 落盘、记录索引
├── Watermark.kt       # 四角水印绘制
└── Settings.kt        # 水印与画幅配置持久化
```

## 已知限制

- 华为 / 鸿蒙安装非应用市场包时会有风险提示，需手动「继续安装」。
- 不同桌面主题会给图标加圆形底盘，应用无法控制。
- 应用内档案索引保存在私有目录，卸载应用即丢失（照片本身在系统相册里不受影响）。

## 版本

见 [CHANGELOG](docs/CHANGELOG.md)。
