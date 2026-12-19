# Purple Prompt · Start here

Purple Prompt is an unofficial Android voice client built specifically for T3 Code. It is not affiliated with, endorsed by or maintained by T3 Tools, Inc. or OpenAI.

Use this folder on the Linux computer that runs T3 Code. It contains the Android app and the compiled voice service. No Android SDK, npm build or custom MCP server is needed.

1. Sign in as the Linux user running T3 Code. Enable MCP under **Settings → Sharing & access** in T3 Code. Add a project if the list is empty. Install [Codex CLI](https://developers.openai.com/codex/cli/) and use your ChatGPT account.
2. Connect that computer and the Android phone to the same private network. [Tailscale](https://tailscale.com/download) is recommended. The installer offers private HTTPS with Tailscale Serve on port 8443.
3. In a terminal in this folder run `./install.sh`. Review the proposed address and access mode. The default is full T3 access for every paired phone.
4. Scan the private QR code with the Android camera. Download and install the app, return to the same page and tap **Open Purple Prompt**. Confirm the server name. The link works once for ten minutes. Keep it private.
5. Pick a project, tap the microphone, grant microphone access and ask “Which projects do I have in T3?”

## Android voice fallback

If GPT-Live is unavailable, choose **Settings → Voice mode → Android voice** between calls. This keeps your current service connection and main threads. To use the app without a Purple Prompt service, choose **Set up Purple Prompt → Paste MCP URL** and approve your phone’s direct access to a reachable HTTPS T3 MCP server. Android speech services may use the network.

## Useful commands

- `./install.sh --check` diagnoses local setup and an installed service. It never starts a voice call.
- `./install.sh --pair` shows a new QR code and link. Copy the full link and tap **Set up Purple Prompt → Paste pairing link** if the phone browser does not open the app.
- `./install.sh --url https://talk.example.net` uses your own private reverse proxy on a new installation. Forward it to `127.0.0.1:9130`.
- `./install.sh --help` lists all options.

For updates, run `./install.sh` from the new kit and install the signed APK over the existing app. Keep your current installation and pairing. Avoid sharing the terminal or pairing screen.

[Full guide and troubleshooting](https://github.com/ssalentin/purpleprompt/blob/main/docs/voice-service.md) · [Android releases](https://github.com/ssalentin/purpleprompt/releases) · [Privacy](https://github.com/ssalentin/purpleprompt/blob/main/SECURITY.md)

The ChatGPT integration depends on an experimental Codex feature and account availability. API billing requires separate server configuration. The service uses T3’s built-in MCP on loopback. The phone sends audio and, when explicitly enabled, camera video to OpenAI over WebRTC.

For the new GPT-Live 1.2 camera controls and image checks, install service 0.9.4 before the matching APK. With automatic checks enabled, the phone sends a still image when sharing starts and when the view changes. Checks through the service use your ChatGPT allowance, up to six per minute. The API uses the live video track. [Camera settings and data flow](https://github.com/ssalentin/purpleprompt/blob/main/docs/voice-service.md#share-the-camera)
