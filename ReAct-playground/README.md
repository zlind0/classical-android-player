# ReAct playground

在 nostalgiaPod 中打开 **设置 → Siri → 导出本地音乐数据库**，再将 SQLite 文件复制到电脑。新版快照包含当前本地曲库中可用的曲目、设备路径、CUE 分段，以及按 App 的标题合并规则、开关和专辑顺序生成的作品聚合。已有旧版快照仍可以查单曲，重新导出即可使用聚合。

## 运行

需要 Python 3、支持 FTS5 的 SQLite，以及兼容 Chat Completions 的模型端点。需要鉴权时设置 `OPENAI_API_KEY`。模型端点收到用户请求和工具返回的曲目元数据，条目 ID 使用每次运行生成的六位随机 `[0-9a-z]` 字符串。

```sh
python3 ReAct-playground/playground.py /path/to/nostalgiaPod-music.sqlite \
  "我想听贝多芬第三钢琴协奏曲" \
  --base-url http://localhost:8000/v1 --model YOUR_MODEL --interactive
```

也可以设置 `OPENAI_BASE_URL` 和 `OPENAI_MODEL`。`--trace` 将动作和观察结果打印到 stderr。stdout 的 JSON 中，`status: "selected"` 表示选中了曲目，`tracks` 按模拟播放顺序返回单曲。每首的 `id` 是本次运行的短 ID，`sqlite_id` 是用于本地核对的原始 SQLite ID。重复传入 `--expect-id` 可按数量和顺序精确核验原始 SQLite ID。

`--interactive` 会持续等待用户输入，保留曲库查询结果和短 ID，输入 `/quit` 或发送 EOF 结束。省略初始请求也会进入交互。单次运行如果模型追问，JSON 状态为 `awaiting_input`。直接回答时状态为 `answered`。交互退出时，如果曾选中过曲目，stdout 会输出最近一次模拟播放结果。退出码 `0` 表示正常返回，`1` 表示达到步骤上限或 `--expect-id` 核验失败，`2` 表示运行出错。

### 语音对话

在 Mac 上用 `--voice` 启用系统语音播报，可传语音名称，例如 `--voice Tingting`。用 `say -v '?'` 查看本机语音。用 `--mic --asr-model MODEL` 启用麦克风输入。等待回复时按回车开始录音，默认录 8 秒，也可以直接打字。录音需要安装 FFmpeg 并允许终端访问麦克风。

```sh
python3 ReAct-playground/playground.py ReAct-playground/nostalgiaPod-music.sqlite \
  "我的曲库里有哪些巴托克的作品？" --model YOUR_MODEL \
  --mic --asr-model YOUR_ASR_MODEL --voice Tingting
```

录音发送到兼容的语音转写端点，转写文字进入当前对话。转写默认使用聊天端点，也可以单独设置 `--asr-base-url` 和 `ASR_API_KEY`。可通过 `--audio-device` 指定麦克风，通过 `--record-seconds` 设置录音长度。音乐播放仍为模拟。

[FFmpeg 的 macOS 录音设备说明](https://ffmpeg.org/ffmpeg-devices.html#avfoundation) · [语音转写 API](https://developers.openai.com/api/docs/guides/speech-to-text)

## 工具

| 工具 | 行为 |
| --- | --- |
| `search(query, expand=false, limit=50, offset=0)` | 全文搜索曲目标题、作品标题、乐章名、艺术家、专辑、作曲家和流派。查询使用单个字符串，支持 `&`、`|` 和括号，例如 `Chopin&(Raindrop|Prelude No. 15|Op. 28 No. 15)`，其中 `&` 优先于 `|`。默认将匹配到的作品各返回一次，`expand=true` 返回单曲。 |
| `album_entries(entry_id, before=2, after=2, expand=false, limit=50, offset=0)` | 按当前视图返回锚点及其前后条目。前后数量可独立设置，`0` 只看锚点对应的内容，`"INF"` 延伸到该侧专辑边界。两侧均为 `"INF"` 时可分页查看整张专辑。默认按作品聚合。展开作品锚点时，前后范围从其首尾乐章算起。 |
| `composition_tracks(composition_id, limit=50, offset=0)` | 按播放顺序查看作品里的曲目和乐章名。 |
| `speak(text)` | 给出适合口头表达的简短答复或追问。 |
| `listen()` | 等待用户下一轮输入，交互模式支持打字和可选的麦克风。 |
| `play_tracks(track_ids)` | 接受单曲和作品短 ID，按顺序解析为确切的 SQLite 曲目。选择作品时会纳入该作品的全部乐章。此工具模拟播放并结束本轮请求。 |

每个查询工具的 `limit` 默认 50，最大 100。返回的 `next_offset` 可直接用于同一次查询的下一页。

提示词优先引导模型使用作品聚合。完整作品通常只需搜索并选择一个作品 ID。指定乐章时，可以查看聚合内部或展开搜索。
