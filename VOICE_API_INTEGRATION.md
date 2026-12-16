# 🎙️ Voice API Integration - ElevenLabs + Deepgram

## ✅ Kya Add Kiya:

### 1. **ElevenLabs TTS Engine** (`ElevenLabsTtsEngine.kt`)
- High-quality voice synthesis
- Multiple voice options (Jarvis, Maya, Friendly)
- Free tier: 10,000 characters/month
- API: https://elevenlabs.io

### 2. **Deepgram ASR Client** (`DeepgramAsrClient.kt`)
- High-quality speech recognition
- Better accuracy than Android SpeechRecognizer
- Supports Hindi/Hinglish
- Free tier available
- API: https://deepgram.com

### 3. **SettingsManager Updates**
- `getElevenLabsApiKey()` / `setElevenLabsApiKey()`
- `getDeepgramApiKey()` / `setDeepgramApiKey()`
- `getUseElevenLabsTts()` / `setUseElevenLabsTts()`
- `getUseDeepgramAsr()` / `setUseDeepgramAsr()`
- `getElevenLabsVoiceId()` / `setElevenLabsVoiceId()`

### 4. **TextToSpeechHelper Updates**
- Priority: ElevenLabs → Piper → Android TTS
- Automatic fallback if ElevenLabs fails
- Seamless integration

---

## 🚀 Setup Instructions:

### **Step 1: Get API Keys**

#### ElevenLabs (TTS):
1. Go to https://elevenlabs.io
2. Sign up (free tier: 10,000 chars/month)
3. Go to Profile → API Keys
4. Copy your API key

#### Deepgram (ASR):
1. Go to https://deepgram.com
2. Sign up (free tier available)
3. Go to API Keys
4. Copy your API key

### **Step 2: Add API Keys to App**

**Option A: Via Settings (Recommended)**
```kotlin
val settings = SettingsManager(context)
settings.setElevenLabsApiKey("sk_...")
settings.setDeepgramApiKey("...")
settings.setUseElevenLabsTts(true)
settings.setUseDeepgramAsr(true)
```

**Option B: Via local.properties (Build time)**
```properties
ELEVENLABS_API_KEY=sk_...
DEEPGRAM_API_KEY=...
```

### **Step 3: Choose Voice**

```kotlin
// Available voices:
val VOICE_JARVIS = "JBFqnCBsd6RMkjVDRZzb" // George - British male
val VOICE_MAYA = "21m00Tcm4TlvDq8ikWAM"   // Rachel - Female
val VOICE_FRIENDLY = "EXAVITQu4vr4xnSDxMaL" // Bella - Friendly female

settings.setElevenLabsVoiceId(VOICE_JARVIS)
```

---

## 💡 Usage Examples:

### **Example 1: Speak with ElevenLabs**
```kotlin
val ttsHelper = TextToSpeechHelper(context)
ttsHelper.speak("Hello sir, all systems are nominal.")
// Automatically uses ElevenLabs if configured
```

### **Example 2: Transcribe with Deepgram**
```kotlin
val deepgram = DeepgramAsrClient()
val apiKey = settings.getDeepgramApiKey()

deepgram.transcribe(
    audioBytes = audioData,
    apiKey = apiKey,
    language = "en-in", // or "hi-in" for Hindi
    onComplete = { text ->
        Log.d("ASR", "Transcribed: $text")
        // Process the text
    },
    onError = { error ->
        Log.e("ASR", "Error: $error")
    }
)
```

### **Example 3: Check if ElevenLabs is Available**
```kotlin
val settings = SettingsManager(context)
val hasApiKey = !settings.getElevenLabsApiKey().isNullOrBlank()
val isEnabled = settings.getUseElevenLabsTts()

if (hasApiKey && isEnabled) {
    // Use ElevenLabs
} else {
    // Fallback to Piper/Android TTS
}
```

---

## 🎯 Voice Pipeline:

```
User speaks
    ↓
Deepgram ASR (if configured) OR Android SpeechRecognizer
    ↓
Text processed by OfflineBrain or LLM
    ↓
ElevenLabs TTS (if configured) OR Piper OR Android TTS
    ↓
Speaker output
```

---

## 📊 Comparison:

| Feature | ElevenLabs | Piper | Android TTS |
|---------|------------|-------|-------------|
| **Quality** | ⭐⭐⭐⭐⭐ | ⭐⭐⭐ | ⭐⭐ |
| **Speed** | Fast | Fast | Fast |
| **Cost** | Free tier | Free | Free |
| **Offline** | ❌ | ✅ | ✅ |
| **Setup** | API key | Native lib | Built-in |

---

## 🔧 Troubleshooting:

### **ElevenLabs not working?**
1. Check API key is set: `settings.getElevenLabsApiKey()`
2. Check if enabled: `settings.getUseElevenLabsTts()`
3. Check internet connection
4. Check API quota (10,000 chars/month)

### **Deepgram not working?**
1. Check API key is set: `settings.getDeepgramApiKey()`
2. Check if enabled: `settings.getUseDeepgramAsr()`
3. Check internet connection
4. Check audio format (WAV recommended)

### **Fallback not working?**
- Piper should work offline
- Android TTS should always work
- Check logs: `adb logcat | grep JarvisTTS`

---

## 🚀 Next Steps:

1. **Get API keys** from ElevenLabs and Deepgram
2. **Add to Settings** via UI or code
3. **Test voice quality**
4. **Choose best voice** for your use case
5. **Monitor API usage** (free tiers)

---

## 📝 Notes:

- ElevenLabs requires internet connection
- Deepgram requires internet connection
- Piper works offline (no API needed)
- Android TTS always available (fallback)
- Free tiers are generous for personal use

---

**Ab aapka JarvisAI bahut advanced voice assistant ban gaya hai!** 🎉