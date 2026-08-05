---
name: Device Test Report
about: Report injection test results on your device
title: "[TEST] <Device> Android <version>"
labels: testing
assignees: ''
---

## Device Info
- **Model:** (e.g. Samsung Galaxy A25 SM-A256E)
- **Codename:** (e.g. a25x)
- **Android version:**
- **Security patch:**
- **Kernel:**
- **SoC:**

## Test Environment
- **Shizuku version:**
- **Shizuku method:** (wireless ADB / pre-rooted)
- **Target app + version:**
- **Module + version:**

## process_vm_writev Test
```
[ ] PERMITTED - injection possible
[ ] BLOCKED (EPERM) - SELinux blocking shell→untrusted_app
[ ] OTHER error:
```

## Injection Timing
If permitted, what delay worked?
- `INJECTION_DELAY_MS` value tested:
- Result: (hooks fired / too early / too late)

## logcat Output
```
paste relevant PrivilegeKit logcat here
```

## Notes
