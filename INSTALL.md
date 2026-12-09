# Installing Greby on a phone

Needs Android 7 or newer and about 700 MB free space.

## Easiest

1. Get `Greby.apk` onto the phone: USB "Transfer files", or send it to yourself on WhatsApp **as a Document** (photos/videos get compressed).
2. On the phone tap the file → **Install**. Allow "install unknown apps" if asked.

## If it says "App not installed"

- **Huawei Pure mode** blocks apps not from AppGallery: Settings → System & updates → Pure mode → off (or turn off "Enhanced protection").
- Or install over USB: turn on Developer options (tap Settings → About phone → Build number 7 times), turn on USB debugging, then run `adb install -r Greby.apk`.

## First start

The first launch shows "Unpacking brain… %" while the model is copied out of the app. After that it starts quickly.

## Voice calls

Greby uses the phone's own speech recognition. If it asks for the offline pack: Google app → Settings → Voice → Offline speech recognition → download your language. Allow the microphone the first time you call.
