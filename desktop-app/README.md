# iTunes

iTunes 局域网资料库共享协议的桌面提供端（Windows / macOS / Linux）。

用 Tauri 2（Rust + React）实现。把本机文件夹添加为共享目录后，扫描结果存入本地 SQLite，
并通过局域网 HTTP 暴露给 iTunes 手机端浏览 / 播放。协议细节见仓库根目录的
[`remote_database.md`](../remote_database.md)。

## 功能

- **三类共享目录**
  - 音乐：按曲目浏览
  - 有声书：每个子文件夹是一本书
  - 书籍：EPUB / MOBI / AZW3 / PDF / TXT
- **音乐两种归类方式**
  - `ID3 标签`：艺人 / 专辑 / 碟号 / 曲号取自内嵌标签
  - `兼容模式`：外层文件夹 = 艺人，内层文件夹 = 专辑
- **视频只共享音频**：视频容器会被扫描为曲目 / 章节，播放时用 ffmpeg 提取音轨并缓存为 m4a，
  客户端不会下载视频数据。
- **扫描后预览**：艺人 / 专辑 / 曲目、有声书章节、书籍列表都可在应用内直接查看与试听。
- **协议服务端**：mDNS + UDP 发现、`/library/*`、`/media/*`，支持 HTTP Range。
- **高效 SQLite 存储**：WAL、批量事务、预编译语句、增量扫描（按 `size + mtime` 跳过未变化文件），
  封面按目录去重存储。

## 网页播放器

桌面应用启动后直接进入网页播放器。点击左侧栏底部的齿轮可打开媒体库管理窗口，
添加共享目录或管理扫描、随机规则和公网中继。也可以在浏览器打开管理窗口侧栏显示的地址，例如
`http://192.168.1.3:8080/`。本机媒体来自桌面应用已扫描的共享目录。
局域网来源通过 mDNS 和 UDP 自动发现。

音乐页支持曲目列表、专辑墙、艺人分栏、流派和最近添加视图。
曲目表可隐藏列、拖动列宽和按住 Shift 进行多列排序。
上下方向键在列表移动焦点，回车播放，空格暂停或继续。
顶部可切换随机播放、单曲或列表循环，点击时间切换已播或剩余时间，
点击曲名或封面查看正在播放的详细资料。

可以将曲目拖到普通歌单，也可以勾选曲目后从曲目表加入歌单。
智能歌单根据当前来源的播放次数、年份和流派规则筛选。
通过右键或歌单的更多按钮编辑、删除和导出 M3U8。
歌单、完整播放次数和播放器偏好保存在当前浏览器配置中。歌单会保留暂时离线的曲目引用。
有声书使用同一播放器，图书页可搜索快扫书库、随机选书和下载原文件。
音频解码由当前浏览器或桌面 WebView 提供。

播放器会持续保存当前来源、浏览位置、播放队列和进度。重新打开时会在同一个浏览器配置中恢复，
浏览器要求手动开始音频时，恢复后的曲目会停在原来的进度。

局域网目录缓存在桌面应用数据目录的 `cache/remote-libraries.sqlite3` 中，按设备 ID 存储。
打开已浏览过的远程来源时可先读取缓存，桌面端会用库版本判断是否需要更新。
离线时仍可浏览已缓存的目录。封面和音频按需从原设备读取。

在 **设置 → LLM 设置** 填写 OpenAI 兼容服务的完整 Chat Completions 地址、模型名称和可选 API Key。
测试连接后保存即可生效。可指定翻译目标语言，分别配置曲名翻译、作品讲解和乐章讲解提示词。
**LLM 设置 → 备份** 可导出和恢复已保存的配置。备份文件含明文密钥，请妥善保管。


顶部 **翻译** 开关显示已同步的曲名、艺人和专辑译文，播放时自动补齐缺失的译文。
**讲解** 可选择关闭、单次或常开。启用常开后，切歌时会优先查找手机同步的讲解并用晓晓朗读。
开启讲解后，在「正在播放」详情中也能阅读讲解文字。生成需要 Python 3，文字阅读无需语音许可证。
同一专辑启用标题合并后，播放器按手机端默认规则拆分作品和乐章。翻译分别缓存两段原文。
讲解一次请求同一作品中缺失的总述和乐章短评，每批最多 100 个乐章。单曲只生成作品总述。
两端需保持专辑曲目、排序和标签一致，并在手机端启用乐章简述以使用分组讲解。
桌面服务每 30 秒自动检查局域网设备的缓存条数。
桌面端保留已有条目，并通过 Android 使用的 `/translation/stats`、
`/translation/all`、`/intro/stats`、`/intro/all` 接口分享合并后的缓存。
手机端启用相应的局域网同步后，可以拉取桌面端的资源。
翻译语言名称要和手机端一致，默认是 `简体中文`。

生成和朗读由运行桌面应用的主机处理。LLM 服务地址、模型和密钥均留空时，使用以下环境变量。语音和 Python 路径始终从环境变量读取。

| 变量 | 用途 |
| --- | --- |
| `POD_LLM_URL` | OpenAI 兼容的完整 Chat Completions URL |
| `POD_LLM_MODEL` | 生成翻译和讲解使用的模型 |
| `POD_LLM_KEY` | 模型服务需要验证时使用的 API key |
| `POD_PYTHON` | Python 可执行文件的路径，默认 Windows 用 `python`，macOS 和 Linux 用 `python3` |
| `POD_XIAOXIAO_LICENSE` | Microsoft Embedded Speech 晓晓模型许可证 |

在 `POD_PYTHON` 对应的 Python 环境安装
`azure-cognitiveservices-speech-embedded`。朗读走 Microsoft Embedded Speech，
生成离线 WAV 并交给同一网页播放。桌面安装包从 Android 已有的
`app/src/main/assets/msvoice/zh-CN-XiaoxiaoNeural` 打包同一套模型。

## 目录结构

```text
desktop-app/
├── index.html
├── package.json
├── vite.config.ts
├── scripts/gen-default-cover.mjs   # 生成无封面时的占位图
├── src/                            # React 前端
│   ├── App.tsx
│   ├── api.ts                      # invoke 封装与 TS 类型
│   ├── player.ts
│   └── components/
└── src-tauri/
    ├── Cargo.toml
    ├── tauri.conf.json
    ├── capabilities/default.json
    ├── icons/
    ├── assets/default-cover.png
    └── src/
        ├── lib.rs                  # Tauri 启动、状态、命令注册
        ├── commands.rs             # 前端可调用的命令
        ├── db.rs                   # SQLite schema / 查询 / 版本签名
        ├── scanner.rs              # 三类目录扫描与增量写入
        ├── meta.rs                 # lofty 音频标签 + EPUB 元数据
        ├── media.rs                # ffmpeg 检测、视频音轨提取缓存
        ├── http_server.rs          # 协议 HTTP 服务（axum）
        ├── discovery.rs            # mDNS + UDP probe/offer
        ├── models.rs
        └── util.rs
```

## 开发与构建

需要 Node.js 20+、Rust 1.85+，以及各平台 Tauri 的系统依赖
（macOS 需要 Xcode Command Line Tools，Linux 需要 WebKitGTK 等，Windows 需要 WebView2）。

```bash
cd desktop-app
npm install
npm run tauri:dev          # 开发
npm run tauri:build        # 生成当前平台安装包
```

跨平台打包建议分别在各自系统上执行 `npm run tauri:build`（Tauri 不提供可靠的交叉编译）。

可选依赖：`ffmpeg` / `ffprobe` 需在 `PATH` 中。没有 ffmpeg 时：

- 视频文件的时长会显示为未知；
- 视频音轨会回退为直接返回原文件（音频仍可播放，但客户端会拿到视频容器）；
- 普通音频文件不受影响。

可以用环境变量指定可执行文件路径：`FFMPEG_PATH` / `FFPROBE_PATH`。

## 数据存储

数据库位于 Tauri 的 app data 目录：

- macOS：`~/Library/Application Support/com.itunes/library.db`
- Windows：`%APPDATA%\com.itunes\library.db`
- Linux：`~/.local/share/com.itunes/library.db`

同目录下的 `cache/audio/` 保存从视频提取出来的 m4a 音轨缓存。

主要表：

| 表 | 说明 |
| --- | --- |
| `roots` | 共享目录：路径、类型、音乐模式、扫描状态、条目数 |
| `tracks` | 音乐曲目：标签、时长、曲号/碟号、`from_video`、封面键 |
| `audiobooks` / `audiobook_chapters` | 有声书与章节 |
| `books` | 书籍：书名、作者、格式、封面 |
| `art` | 封面二进制，按 `album:<root>:<dir-hash>` / `audiobook:*` / `book:*` 去重 |
| `meta` | 设备 id / 名称、资料库版本与内容签名 |

写入策略：

- 扫描先收集文件、读取标签（**不持有数据库锁**），随后在一个事务里批量 upsert；
- 用 `scan_token` 标记本轮见到的行，扫描结束删除本轮未见的行；
- 未变化文件（`size` 与 `mtime` 相同）跳过标签读取，只刷新 `scan_token`；
- `/library/all` 使用带索引的排序查询，一次构建完整快照。

## 与协议的对应关系

| 协议接口 | 实现 |
| --- | --- |
| `GET /library/version` | `meta.library_version`，内容签名变化时才更新 |
| `GET /library/all` | 由 SQLite 生成，`musicPathOrder` 在有兼容模式目录时为 `true` |
| `GET /media/music?id=` | 曲目 id（数字字符串） |
| `GET /media/audiobook?path=` | 已登记的章节绝对路径 |
| `GET /media/ebook?path=` | 已登记的书籍绝对路径 |
| `GET /media/songart?id=` | `tracks.art_key` → `art` 表，无封面返回内置占位图 |
| `GET /media/cover?kind=&key=` | 有声书 id / 书籍路径 |

- HTTP 端口优先 `8080..8099`，全部占用时使用系统临时端口；
- 所有媒体接口支持 `Range`，非法范围返回 `416` 与 `Content-Range: bytes */<total>`；
- mDNS 服务类型 `_aurora-cast._tcp.local.`，UDP `47823` 处理 `probe` 并周期广播 `offer`；
- 只返回数据库中已登记的 id / path，不按客户端传入路径直接读文件。

## 扫描规则细节

### 音乐

- 支持的音频扩展名见 `util.rs`，视频容器同样会被收录（`from_video = 1`）。
- ID3 模式：`artist` 缺失时回退 `album artist`，仍为空则显示为“未知艺人”；
  `album` 缺失时回退所在文件夹名。
- 兼容模式：`相对路径/艺人/专辑/文件`，曲号缺失时从文件名前缀数字推断。
- 专辑封面优先使用目录内的 `cover.*` / `folder.*` / `front.*`，否则取该目录第一个
  内嵌封面，整个目录只存一份。
- `path_order`（专辑内按路径排序）是协议中的全局开关，因此只要存在一个兼容模式音乐目录，
  整个资料库都会按路径排序。

### 有声书

- 根目录下每个子文件夹是一本书；直接放在根目录的音频归为“以目录名命名”的一本。
- 章节顺序：曲号（优先，缺失沉底），其次按路径自然序。
- 书本封面优先目录封面，其次第一章的内嵌封面。

### 书籍

- EPUB 从 `META-INF/container.xml` → OPF 读取 `dc:title` / `dc:creator` 与封面图；
- 其他格式使用文件名作为书名，不提取封面。

## 已知限制

- 视频音轨提取依赖 ffmpeg；首次播放某个视频文件时会有一次转码延迟，之后走缓存。
- 兼容模式与 ID3 模式可以同时存在，但排序开关是全局的（协议限制）。
- 扫描是手动的；不会监听文件系统变化。重新扫描是增量的。
- 不做鉴权，安全性依赖局域网本身（与协议一致）。
