# Hunter TTS & Open-Source Notices

Jarvis's default "Hunter voice" is the on-device PocketTTS engine (the same engine
family used by the Maya app, internally called *hunter-ondevice*), running the
public Hindi model. Jarvis also reuses or references other open-source components
from Maya's stack. **The same credits, source links and bundled license texts are
available in the app: Settings → Open Source Credits** (`CreditsActivity`).

## Components used in Jarvis

| Component | Source | License | Used for |
|---|---|---|---|
| Pocket TTS Hindi model | [saryps-labs/pocket-tts-hindi](https://huggingface.co/saryps-labs/pocket-tts-hindi) | CC BY 4.0 | Hindi voice weights (external `/sdcard/Download/pocket-tts/`) |
| Kyutai Pocket TTS | [kyutai-labs/pocket-tts](https://github.com/kyutai-labs/pocket-tts) | MIT | Base architecture, inference code, Mimi codec weights |
| Pocket TTS code / weights | [kyutai/pocket-tts](https://huggingface.co/kyutai/pocket-tts) | MIT / CC BY 4.0 | Upstream model |
| PocketTTS.cpp native runtime (`libpockettts_jni.so`) | [VolgaGerm/PocketTTS.cpp](https://github.com/VolgaGerm/PocketTTS.cpp) | MIT | On-device CPU inference JNI library |
| SentencePiece | [google/sentencepiece](https://github.com/google/sentencepiece) | Apache 2.0 | Tokenizer (`tokenizer.model`) for PocketTTS |
| ONNX Runtime 1.20.0 | [microsoft/onnxruntime](https://github.com/microsoft/onnxruntime) | MIT | ONNX graph inference |
| WebRTC AEC3 | [webrtc.googlesource.com/src](https://webrtc.googlesource.com/src) | BSD 3-Clause + patent grant | Software echo cancellation for barge-in |
| Maya AEC3 JNI wrapper (`libmaya_aec3.so` / `Aec3Native`) | [piashmsubd/Maya-ai-automation-android](https://github.com/piashmsubd/Maya-ai-automation-android) | MIT | JNI bridge around WebRTC AEC3 |
| Maya AI app | [piashmsubd/Maya-ai-automation-android](https://github.com/piashmsubd/Maya-ai-automation-android) | MIT | Hunter engine integration, barge-in design reference |
| Vosk / vosk-android | [alphacephei/vosk-api](https://github.com/alphacephei/vosk-api) | Apache 2.0 | Optional on-device Hindi STT (`/sdcard/Download/vosk-hi/`) |
| Nunito font | [googlefonts/nunito](https://github.com/googlefonts/nunito) | SIL OFL 1.1 | Rounded UI font on the Open Source Credits screen |
| Microsoft Fluent UI Emoji | [microsoft/fluentui-emoji](https://github.com/microsoft/fluentui-emoji) | MIT | UI emoji assets |
| JetBrains Mono | [JetBrains/JetBrainsMono](https://github.com/JetBrains/JetBrainsMono) | SIL OFL 1.1 | UI monospace font |
| Rajdhani | [itfoundry/rajdhani](https://github.com/itfoundry/rajdhani) | SIL OFL 1.1 | UI display font |

## Reviewed / referenced from Maya (not bundled in the APK)

| Component | Source | License | Status / note |
|---|---|---|---|
| Indus-Labs `indus-pocket-tts` | [Indus-Labs/indus-pocket-tts](https://huggingface.co/Indus-Labs/indus-pocket-tts) | CC BY 4.0 (weights), MIT (scripts/normalizer) | Hindi/Hinglish 6-layer distilled PocketTTS (110M, 24 kHz, new 4000-token SentencePiece, Inaya voice). Weights are PyTorch `safetensors` (~438 MB); not yet converted to an ONNX layout for the current native runtime, so not bundled. |
| DTLN-aec | [breizhn/DTLN](https://github.com/breizhn/DTLN) | MIT | Dual-signal AEC TensorFlow Lite models (`dtln_aec_128`). Evaluated; not bundled (needs TFLite runtime + ~7 MB models + echo-reference wiring). |
| YAMNet | [tensorflow/models — audioset/yamnet](https://github.com/tensorflow/models/tree/master/research/audioset/yamnet) | Apache 2.0 | Audio event model (521 classes, e.g. laughter). Evaluated; not bundled (TFLite runtime + ~5 MB model). |
| pywebrtc-audio | [strands-labs/pywebrtc-audio](https://github.com/strands-labs/pywebrtc-audio) | Apache 2.0 | Python bindings for WebRTC APM (AEC3, NS, AGC2, VAD). Reference only; Android uses the native WebRTC AEC3 library above. |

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
`sentencepiece-apache-2.0.txt`, `onnxruntime-mit.txt`, `onnxruntime-third-party.txt`,
`webrtc-bsd-3.txt`, `webrtc-third-party.txt`, `maya-mit.txt`, `vosk-apache-2.0.txt`,
`nunito-ofl.txt`, `fluentui-emoji-mit.txt`, `jetbrains-mono-ofl.txt`,
`rajdhani-ofl.txt`, `pocket-tts-hindi-notice.txt`, `indus-pocket-tts-licence.txt`,
`dtln-aec-mit.txt`, `yamnet-apache-2.0.txt`, `pywebrtc-apache-2.0.txt`.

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
