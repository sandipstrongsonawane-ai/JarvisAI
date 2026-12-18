# Hunter TTS & Open-Source Notices

Jarvis's default "Hunter voice" is the on-device PocketTTS engine (the same engine
family used by the Maya app, internally called *hunter-ondevice*), running the
public Hindi model. Only components actually used by the app are credited.
**The same credits, source links and bundled license texts are available in the
app: Settings → Open Source Credits** (`CreditsActivity`).

## Components actually used in Jarvis

| Component | Source | License | Where it is used |
|---|---|---|---|
| Pocket TTS Hindi model | [saryps-labs/pocket-tts-hindi](https://huggingface.co/saryps-labs/pocket-tts-hindi) | CC BY 4.0 | Hindi voice weights loaded from `/sdcard/Download/pocket-tts/` |
| Kyutai Pocket TTS | [kyutai-labs/pocket-tts](https://github.com/kyutai-labs/pocket-tts) | MIT | Base architecture, inference design, Mimi codec |
| PocketTTS.cpp native runtime (`libpockettts_jni.so`) | [VolgaGerm/PocketTTS.cpp](https://github.com/VolgaGerm/PocketTTS.cpp) | MIT | On-device CPU inference JNI library |
| SentencePiece | [google/sentencepiece](https://github.com/google/sentencepiece) | Apache 2.0 | Tokenizer (`tokenizer.model`) loaded by the PocketTTS engine |
| ONNX Runtime 1.20.0 | [microsoft/onnxruntime](https://github.com/microsoft/onnxruntime) | MIT | ONNX graph inference (`libonnxruntime.so` is linked by `libpockettts_jni.so`) |
| Vosk / vosk-android | [alphacephei/vosk-api](https://github.com/alphacephei/vosk-api) | Apache 2.0 | Optional offline Hindi STT (`/sdcard/Download/vosk-hi/`; Settings toggle) |
| WebRTC AEC3 | [webrtc.googlesource.com/src](https://webrtc.googlesource.com/src) | BSD 3-Clause + patent grant | Software echo cancellation during Hunter playback in `Aec3Bridge` / `BargeInDetector` |
| Maya AEC3 JNI wrapper + engine (`libmaya_aec3.so`, `libpockettts_jni.so`, `Aec3Native`) | [piashmsubd/Maya-ai-automation-android](https://github.com/piashmsubd/Maya-ai-automation-android) | MIT | JNI bridge around WebRTC AEC3 and the PocketTTS native integration |
| Nunito font | [googlefonts/nunito](https://github.com/googlefonts/nunito) | SIL OFL 1.1 | Rounded UI font on the Open Source Credits screen only |

## Attribution (CC BY 4.0 requirement)

> Pocket TTS Hindi by Saryps Labs, based on Kyutai Pocket TTS and trained with
> AI4Bharat IndicVoices and Kathbath data. Licensed under CC BY 4.0.

Changes made: the model was exported/quantized to ONNX by the publisher; in Jarvis the
voice prompt was re-encoded from the publisher's sample WAV (no weight modifications).

CC BY 4.0 license: <https://creativecommons.org/licenses/by/4.0/>

## How WebRTC AEC3 is used

`BargeInDetector` listens on a `VOICE_COMMUNICATION` `AudioRecord` while Jarvis speaks.
During Hunter/PocketTTS playback, `PocketTtsEngine` mirrors the PCM written to
`AudioTrack` into `Aec3Bridge`, which resamples 24 kHz → 16 kHz frames based on
`AudioTrack.playbackHeadPosition` and runs 10 ms render/capture pairs through
`libmaya_aec3.so`. This suppresses Jarvis's own voice from the barge-in energy
detector. If AEC3 is unavailable (unsupported ABI, native load failure) or another TTS
engine is speaking, barge-in falls back to the original raw RMS detector.

## License texts bundled in the APK

Individual license texts are stored under `app/src/main/assets/licenses/` and can be
read in-app from Settings → Open Source Credits:
`cc-by-4.0.txt`, `kyutai-pocket-tts-code-mit.txt`, `pockettts-cpp-mit.txt`,
`sentencepiece-apache-2.0.txt`, `sentencepiece-third-party.txt`,
`onnxruntime-mit.txt`, `onnxruntime-third-party.txt`, `webrtc-bsd-3.txt`,
`webrtc-third-party.txt`, `maya-mit.txt`, `vosk-apache-2.0.txt`,
`pocket-tts-hindi-notice.txt`, `nunito-ofl.txt`.

## Model files (not bundled in the APK)

The ~200 MB ONNX graphs + `tokenizer.model` + `voice.npy` live in
`/sdcard/Download/pocket-tts/` (downloaded from the Hugging Face repo above).
`PocketTtsEngine` loads them via the extracted JNI library; if the files are missing,
Jarvis falls back to Gemini/Piper/Android TTS.

The optional Vosk model lives in `/sdcard/Download/vosk-hi/`
(`vosk-model-small-hi-0.22`).

## Privacy

Everything runs on-device. No audio, text, or usage data leaves the phone for TTS or
for AEC3 processing.
