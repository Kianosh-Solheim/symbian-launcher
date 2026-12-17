# Pi Voicemail

Answers missed calls on a Raspberry Pi, records the message, transcribes it in Norwegian with
Whisper, and shows it in a small web inbox you can open from any device.

```
Mobile ──Bluetooth──▶ XLink ──phone cable──▶ Grandstream HT813 (LINE / FXO) ──Ethernet──▶ router ◀── Raspberry Pi
                                                                                                  Asterisk → recording
                                                                                                  Whisper  → text
                                                                                                  Inbox    → http://<pi>:8090
```

The core is Asterisk, so other ways in (for example a 4G modem with its own SIM) can be added
later without changing the inbox or transcription.

## 1. Install on the Pi

Needs Raspberry Pi OS based on Debian 13 "Trixie" (the current release). Then:

```
sudo apt install -y git
git clone --depth 1 https://github.com/Kianosh-Solheim/symbian-launcher
cd symbian-launcher/voicemail-pi
sudo bash install.sh
```

It takes 5–15 minutes (the speech model is downloaded once). At the end it prints the inbox
address, its password, and the details for the HT813. They are also kept in
`/etc/voicemail/config.json`.

Give the Pi a fixed address in your router (DHCP reservation) so the HT813 always finds it.

## 2. Wire it up

1. XLink **phone** socket → phone cable → HT813 **LINE** socket (the FXO port).
2. HT813 **LAN** socket → your router (the Pi is on the same network).
3. Open the HT813's web page (its address is in your router's device list; the password is on its sticker, often `admin`).

## 3. HT813 settings — **FXO Port** tab

| Setting | Value |
|---|---|
| Primary SIP Server | the Pi's address, e.g. `192.168.1.50` |
| SIP User ID / Authenticate ID | `ht813` |
| Authenticate Password | the SIP password the installer printed |
| SIP Registration | Yes |
| Unconditional Call Forward to VoIP | User ID `voicemail`, SIP Server = the Pi's address, Port `5060` |
| Number of Rings (before it answers) | `4` ≈ 20–25 s. More rings = longer before voicemail answers |
| Caller ID Scheme | Bellcore/Telcordia (what the XLink sends) |
| Current Disconnect | Yes (so it notices when the caller hangs up) |
| PSTN Ring Thru FXS | No |

Names can differ a little between firmware versions. Press **Apply** and restart the HT813.
The inbox shows **line: connected** when the HT813 has logged in to the Pi.

## 4. Turn off (or delay) the carrier's voicemail

Your operator's voicemail also answers unanswered calls, usually after 15–25 s. Either switch it
off by dialling `##61#` on the phone, or make it wait 30 s so the Pi always comes first:
`**61*<your operator's voicemail number>**30#`.

## 5. Your greeting

Open the inbox → **Greeting**. Upload any audio file, or press **Record** (recording in the
browser needs the HTTPS address from step 6). A Norwegian default greeting is installed.

## 6. Reach the inbox from anywhere (private)

Install Tailscale (free) on the Pi and on your phone/PC, signed in to the same account:

```
curl -fsSL https://tailscale.com/install.sh | sh
sudo tailscale up
sudo tailscale serve --bg 8090
```

The inbox is then at `https://<pi-name>.<your-tailnet>.ts.net` on your own devices only; it is
never on the open internet.

## Options

Edit `/etc/voicemail/config.json`, then `sudo systemctl restart voicemail-worker voicemail-web`.

- `model`: `auto` (medium on a Pi 5, small on a Pi 4), or `small`, `medium`, `large-v3`.
- `ntfy_topic`: a private topic name to get a push notification with the text, via the free ntfy app.
- `web_password`, `api_token`: for the inbox and for other apps (send the token as `X-Token`).

## API

- `GET /api/messages`: list with number, name, time, duration, transcript, heard
- `GET /audio/<id>`: the recording (WAV)
- `POST /api/messages/<id>/heard`, `DELETE /api/messages/<id>`
- `GET` / `POST /api/greeting`: current greeting / upload a new one

## Troubleshooting

- `sudo asterisk -rx "pjsip show contacts"`: is the HT813 logged in?
- `journalctl -u voicemail-worker -f`: watch transcriptions happen.
- Test: call your mobile from another phone and let it ring.
