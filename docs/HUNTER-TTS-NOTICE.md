# Hunter TTS (PocketTTS Hindi) — Third-Party Notices

Jarvis's default "Hunter voice" is the on-device PocketTTS engine (the same engine
family used by the Maya app, internally called *hunter-ondevice*), running the public
Hindi model.

## Components & licenses

| Component | Source | License |
|---|---|---|
| Hindi model weights (ONNX) | [saryps-labs/pocket-tts-hindi](https://huggingface.co/saryps-labs/pocket-tts-hindi) | CC BY 4.0 |
| Base model | [kyutai/pocket-tts](https://huggingface.co/kyutai/pocket-tts) | MIT (code) / see model card |
| Native runtime (`libpockettts_jni.so`, PocketTTS.cpp lineage) | [VolgaGerm/PocketTTS.cpp](https://github.com/VolgaGerm/PocketTTS.cpp) | MIT |
| Tokenizer | SentencePiece | Apache 2.0 |
| ONNX Runtime 1.20.0 | [microsoft/onnxruntime](https://github.com/microsoft/onnxruntime) | MIT |
| Voice prompt (`voice.npy`) | HF sample `voice_02_f.wav` from the same repo, re-encoded offline (Mimi encoder + BOS-before-voice frame) | CC BY 4.0 |

## Attribution (CC BY 4.0 requirement)

> Pocket TTS Hindi by Saryps Labs, based on Kyutai Pocket TTS and trained with
> AI4Bharat IndicVoices and Kathbath data. Licensed under CC BY 4.0.

Changes made: the model was exported/quantized to ONNX by the publisher; in Jarvis the
voice prompt was re-encoded from the publisher's sample WAV (no weight modifications).

## Model files (not bundled in the APK)

The ~200 MB ONNX graphs + `tokenizer.model` + `voice.npy` live in
`/sdcard/Download/pocket-tts/` (downloaded from the Hugging Face repo above).
`PocketTtsEngine` loads them via the extracted JNI library; if the files are missing,
Jarvis falls back to Gemini/Piper/Android TTS.

## Privacy

Everything runs on-device. No audio, text, or usage data leaves the phone for TTS.
