"""Host-side Microsoft Embedded Speech and OpenAI-compatible generation."""
import json
import os
import sys
import urllib.request


def generate(request):
    config = request["config"]
    model = config["model"]
    key = config["key"]
    if request["kind"] == "translation":
        instruction = (f"把音乐元数据、作品名或乐章名翻译成{request['lang']}。保留编号、调性和速度标记，"
                       "已是目标语言则原样返回。只返回译文。\n" + config["translation"])
        content = request["text"]
    elif request["kind"] == "test":
        instruction = "Reply with OK."
        content = "Hello"
    else:
        work = request["content"]
        rules = ["用简体中文为听众讲解音乐，适合直接朗读，避免编造。仅输出 JSON 对象。"]
        if work["need_composition"]:
            rules.extend([
                "composition 为数组，依次写时代背景、作曲家、作品系列三段。"
                "每项含 type（依次为 era、composer、work_series）、keyword（分别用国家,年份、作曲家,年龄、系列名，未知用 null）、text（正文）。",
                config["composition"] or "简明介绍创作背景、作曲家和作品特点。",
            ])
        if work.get("movements"):
            rules.extend([
                "movements 为对象，以输入的四位 id 为键，乐章讲解正文字符串为值。",
                config["movement"] or "简述当前乐章的旋律、节奏和聆听要点，不重复作品总述。",
            ])
        instruction = "\n".join(rules)
        content = json.dumps(work, ensure_ascii=False)
    data = json.dumps({
        "model": model,
        "messages": [{"role": "system", "content": instruction},
                     {"role": "user", "content": content}],
    }).encode()
    headers = {"Content-Type": "application/json"}
    if key:
        headers["Authorization"] = f"Bearer {key}"
    api = urllib.request.Request(config["url"], data=data, headers=headers)
    with urllib.request.urlopen(api, timeout=55) as response:
        answer = json.load(response)["choices"][0]["message"]["content"].strip()
    if request["kind"] == "intro":
        answer = answer[answer.index("{"):answer.rindex("}") + 1]
    return answer.encode()


def speech(request):
    import azure.cognitiveservices.speech as sdk

    config = sdk.EmbeddedSpeechConfig.from_path(request["voiceDir"])
    license_text = os.environ["POD_XIAOXIAO_LICENSE"]
    if not license_text.startswith("Key:"):
        license_text = "Key:" + license_text
    config.set_speech_synthesis_voice(
        "Microsoft Xiaoxiao (Natural) - Chinese (Simplified, China)",
        license_text,
    )
    config.set_speech_synthesis_output_format(sdk.SpeechSynthesisOutputFormat.Riff24Khz16BitMonoPcm)
    synthesizer = sdk.SpeechSynthesizer(speech_config=config, audio_config=None)
    result = synthesizer.speak_text_async(request["text"]).get()
    if result.reason != sdk.ResultReason.SynthesizingAudioCompleted:
        details = result.cancellation_details
        raise RuntimeError(details.error_details if details else str(result.reason))
    return result.audio_data


if __name__ == "__main__":
    payload = json.loads(sys.stdin.buffer.read())
    action = {"speech": speech, "generate": generate}[sys.argv[1]]
    sys.stdout.buffer.write(action(payload))
