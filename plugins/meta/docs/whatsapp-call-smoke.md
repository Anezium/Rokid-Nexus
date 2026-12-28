# WhatsApp call and Rokid camera smoke test

The prototype initiates one-to-one calls from the Meta Messages phone screen.
It uses the existing linked WhatsApp session and Android's phone audio route
(speaker, earpiece, or an Android headset). It does not answer incoming
calls, display the peer's video, or keep a call alive after leaving that
screen. A second phone can receive the call in the official WhatsApp app.

## 1. Voice only

1. On the Nexus phone, open **Meta Messages → WhatsApp → WhatsApp calls**.
   The plugin must already be linked to a test account.
2. Choose a consenting test contact on a different WhatsApp account. Confirm
   **Call** and grant microphone access. Accept in the official app.
3. Check that both people can hear each other. Hang up from each side on
   separate calls. Also cancel a ringing call and leave the Nexus call screen
   while connected. The call and Android microphone indicator must stop.

## 2. Live glasses video

1. With the new phone hub, approve the Meta Messages camera grant and choose
   **Nexus → Settings → Glasses → Live camera app → Meta Messages**. The
   glasses Camera launcher entry should show Meta Messages as its consumer.
2. Start a voice call. Tap **Share Rokid camera**, grant the nearby Wi-Fi
   permission if prompted, then open the Camera entry on the glasses.
3. Accept the video upgrade in official WhatsApp. Check that moving the
   glasses changes the view there in real time, that the view is upright,
   and that two-way audio continues.
4. Stop sharing on the phone and verify the peer's video feed stops while
   voice continues. Close the Camera entry, tap Share Rokid camera again on
   the phone, then reopen Camera. Repeat by closing Camera on the glasses
   instead of tapping Stop.
5. Restore **Automatic** in the hub's live camera setting and verify Lens
   still opens and receives its stream when it is installed and approved.

Run the video test with the phone's Wi-Fi both on and off if mobile data is
available. Both Wi-Fi Direct and reverse hotspot must leave the call's
internet connection available. Check that declining the upgrade or losing
the camera link does not start a new video session without another tap.

This is a manual acceptance checklist, not observed end-to-end evidence.
