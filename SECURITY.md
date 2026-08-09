# Security policy

## Reporting a vulnerability

Please use this repository's private vulnerability-reporting feature when it is
available. Do not include exploit details, credentials, or user data in a public
issue. If private reporting is unavailable, open a minimal issue asking the
maintainers for a private contact channel.

Include the affected component, impact, reproduction conditions, and any known
mitigation. Reports against the current default branch are the priority.

## Deployment boundary

MotionKey's training server is designed for one developer or demo device. It is
unauthenticated, stores uploaded landmark sequences and trained models on disk,
and is not hardened as an internet-facing service. `./scripts/serve.sh` binds to
`127.0.0.1` by default. Only opt into a LAN bind on a trusted network, and never
expose the service directly to the public internet.

Recognition does not use the server: after a model is installed, landmark
processing, classification, and actions remain on the Android device.
