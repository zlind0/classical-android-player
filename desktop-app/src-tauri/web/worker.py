"""Host-side Microsoft Embedded Speech and OpenAI-compatible generation."""
import json
import os
import sys
import urllib.request


def generate(request):
    model = os.environ["POD_LLM_MODEL"]
    key = os.environ.get("POD_LLM_KEY")
    if request["kind"] == "translation":
        instruction = f"Translate the user's text into {request['lang']}. Return only the translation."
        content = request["text"]
    else:
        length = "分段详细" if request["detailed"] else "简要"
        instruction = (f"用简体中文为听众{length}讲解这首音乐。介绍作品背景和可以听到的音乐特征。"
                       "资料不足时明确说明，避免编造。只返回讲解正文。")
        content = json.dumps({"title": request["text"], "artist": request["artist"]}, ensure_ascii=False)
    data = json.dumps({
        "model": model,
        "messages": [{"role": "system", "content": instruction},
                     {"role": "user", "content": content}],
    }).encode()
    headers = {"Content-Type": "application/json"}
    if key:
        headers["Authorization"] = f"Bearer {key}"
    api = urllib.request.Request(os.environ["POD_LLM_URL"], data=data, headers=headers)
    with urllib.request.urlopen(api, timeout=55) as response:
        answer = json.load(response)["choices"][0]["message"]["content"].strip()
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
