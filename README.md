# botaktts

**Easy and lightweight Text to Speech (TTS) for gamers**

## Overview

**botaktts** is a simple, lightweight Text to Speech (TTS) application designed primarily for gamers who prefer using TTS instead of speaking on voice chat. The app connects to a virtual microphone, allowing TTS output to be sent directly to voice applications like Discord, TeamSpeak, or in-game chat.

## Features

- **Lightweight & Fast**: Minimal resource usage, quick startup.
- **Virtual Mic Integration**: Output TTS directly to your voice chat via a virtual microphone.
- **Hotkey Support**: Instantly show or hide the app window with a customizable hotkey for in-game convenience.
- **User Friendly**: Simple interface focused on fast message input and clear controls.
- **OBS Subtitles**: Show what is being spoken on stream by adding the built-in subtitle page as an OBS browser source (enable it in Settings).

## Use Cases

- Gamers who want to communicate without using their own voice.
- Streamers needing to send TTS messages to chat or team.
- Users with speech difficulties who want easy access to TTS.

## Getting Started

1. **Install botaktts**  
   Download and run the application.

2. **Set up your virtual microphone**  
   Make sure a virtual microphone is available and selected in your voice chat application. See: [VB-Audio Cable](https://vb-audio.com/Cable/)

3. **Start using TTS!**  
   Type your message, hit enter, and your message will be spoken through the virtual mic.

## Experimental Windows portable build

On Windows x64, install [Enigma Virtual Box](https://www.enigmaprotector.com/en/downloads.html) and run `.\gradlew.bat :client:createEnigmaPortable`. If Enigma is installed in a custom directory, pass `-PenigmaConsole` with the full path to `enigmavbconsole.exe`.

The build writes `BotakTTS-<version>-EnigmaPortable.exe` to `client/build/distributions`. Keep that filename so the Windows launcher can find its embedded configuration. The NSIS portable build is also available through `:client:createPortable`.

## License

MIT
