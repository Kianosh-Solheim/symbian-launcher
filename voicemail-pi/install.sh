#!/usr/bin/env bash
# Pi Voicemail installer. Run from this folder:  sudo bash install.sh
set -euo pipefail
cd "$(dirname "$0")"
[ "$(id -u)" = 0 ] || { echo "Run with sudo: sudo bash install.sh"; exit 1; }

echo "== Installing packages"
apt-get update -qq
if ! apt-cache show asterisk >/dev/null 2>&1; then
  echo
  echo "Asterisk is not available for this OS version ($(. /etc/os-release; echo "$PRETTY_NAME"))."
  echo "Install the current Raspberry Pi OS (based on Debian 13 'Trixie') and run this again."
  exit 1
fi
DEBIAN_FRONTEND=noninteractive apt-get install -y -qq asterisk ffmpeg sox espeak-ng python3-venv python3-pip curl

echo "== Folders"
install -d -o asterisk -g asterisk -m 2775 /var/lib/voicemail /var/lib/voicemail/{incoming,messages,greeting,models}
install -d -m 755 /opt/voicemail /etc/voicemail
install -m 755 voicemail.py /opt/voicemail/voicemail.py

echo "== Settings"
CFG=/etc/voicemail/config.json
if [ ! -f "$CFG" ]; then
  WEBPW=$(tr -dc 'A-Za-z0-9' </dev/urandom | head -c 12)
  SIPPW=$(tr -dc 'A-Za-z0-9' </dev/urandom | head -c 20)
  TOKEN=$(tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32)
  cat > "$CFG" <<JSON
{
  "web_port": 8090,
  "web_user": "admin",
  "web_password": "$WEBPW",
  "api_token": "$TOKEN",
  "sip_password": "$SIPPW",
  "model": "auto",
  "language": "no",
  "ntfy_topic": ""
}
JSON
fi
chown asterisk:asterisk "$CFG"; chmod 640 "$CFG"
SIPPW=$(python3 -c "import json;print(json.load(open('$CFG'))['sip_password'])")
WEBPW=$(python3 -c "import json;print(json.load(open('$CFG'))['web_password'])")

echo "== Asterisk"
for f in pjsip.conf extensions.conf; do
  [ -f /etc/asterisk/$f ] && [ ! -f /etc/asterisk/$f.orig ] && cp /etc/asterisk/$f /etc/asterisk/$f.orig
done
sed "s/__SIP_PASSWORD__/$SIPPW/" asterisk/pjsip.conf > /etc/asterisk/pjsip.conf
cp asterisk/extensions.conf /etc/asterisk/extensions.conf
# Older Asterisk versions also ship the retired chan_sip, which would grab port 5060.
grep -q '^noload => chan_sip.so' /etc/asterisk/modules.conf 2>/dev/null || echo 'noload => chan_sip.so' >> /etc/asterisk/modules.conf
chown asterisk:asterisk /etc/asterisk/pjsip.conf /etc/asterisk/extensions.conf

echo "== Default greeting and beep"
G=/var/lib/voicemail/greeting
if [ ! -f $G/greeting.wav ]; then
  espeak-ng -v nb -s 150 -w /tmp/greet.wav "Hei. Jeg kan ikke ta telefonen akkurat nå. Legg igjen en beskjed etter pipetonen, så ringer jeg deg tilbake."
  sox /tmp/greet.wav -r 8000 -c 1 -b 16 $G/greeting.wav; rm -f /tmp/greet.wav
fi
sox -n -r 8000 -c 1 -b 16 $G/beep.wav synth 0.45 sine 1000 vol 0.4
chown -R asterisk:asterisk /var/lib/voicemail

echo "== Transcription (Whisper) — this can take a while"
[ -d /opt/voicemail/venv ] || python3 -m venv /opt/voicemail/venv
/opt/voicemail/venv/bin/pip install -q --upgrade pip
/opt/voicemail/venv/bin/pip install -q faster-whisper
echo "   downloading the speech model…"
sudo -u asterisk HF_HOME=/var/lib/voicemail/models VOICEMAIL_CONFIG=$CFG /opt/voicemail/venv/bin/python -c "
import sys; sys.argv=['x']; sys.path.insert(0,'/opt/voicemail')
import voicemail; print('   model:', voicemail.pick_model_name()); voicemail.get_model()"

echo "== Services"
cp systemd/voicemail-*.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable -q --now asterisk voicemail-worker voicemail-web
systemctl restart asterisk voicemail-worker voicemail-web

IP=$(hostname -I | awk '{print $1}')
cat <<DONE

==========================================================
 Pi Voicemail is installed.

 Inbox:     http://$IP:8090    (user: admin   password: $WEBPW)

 HT813 settings (FXO port):
   Primary SIP Server:  $IP
   SIP User ID:         ht813
   Authenticate ID:     ht813
   Password:            $SIPPW
   Forward to VoIP:     voicemail @ $IP
 Full guide: README.md in this folder.
==========================================================
DONE
