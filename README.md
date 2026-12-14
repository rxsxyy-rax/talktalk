# talktalk

An Android app that boosts media volume past the system maximum.

- **Amplifier**: adds up to +15 dB of gain on top of full system volume, applied to all apps' media output.
- **Device profiles**: remembers the amplifier setting for each output device (speaker, headphones, Bluetooth) and restores it when output switches.
- **Notification controls**: adjust the gain or switch the boost off from the notification while other apps play.

## Requirements

- Android 7.0 (API 24) or newer
- Some devices refuse global audio effects. There the boost applies only to apps that announce their audio sessions.

## Build

Open the project in Android Studio, or run:

```sh
./gradlew assembleDebug
```

The release build is signed with the debug key so it installs for local testing. Set up a real keystore before you publish it.

## License

MIT. See [LICENSE.md](LICENSE.md).
