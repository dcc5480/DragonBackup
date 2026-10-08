# Python venv Architecture Mismatch on Apple Silicon

This applies only to the optional Python engine (`"backupEngine": "python"`); the engine
built into the mod needs no Python.

## Problem

When using `/dragonbackup setup` on macOS with Apple Silicon (M1/M2/M3), you may encounter errors like:

```
ImportError: dlopen(...blake3.cpython-39-darwin.so, 0x0002): 
tried: '...' (mach-o file, but is an incompatible architecture (have 'x86_64', need 'arm64e' or 'arm64'))
```

This occurs because:
- **Minecraft Java** runs under Rosetta 2 emulation (x86_64 architecture)
- **Python venv** created by the setup is native arm64
- **Native packages** (blake3, xxhash, numpy) are compiled for arm64, but the x86_64 Python process can't load them

## Solution

### Option 1: Recreate venv with x86_64 architecture (Recommended)

1. Delete the existing venv:
   ```bash
   rm -rf .venv
   ```

2. Create a new x86_64 venv explicitly:
   ```bash
   # Use Rosetta 2 Python (x86_64)
   arch -x86_64 python3 -m venv .venv
   
   # Activate it
   source .venv/bin/activate
   
   # Install packages
   pip install -r requirements.txt --force-reinstall
   ```

3. Update `dragonbackup.json` config to use the correct Python:
   ```json
   {
     "pythonExecutable": "<path-to-repo>/.venv/bin/python3",
     ...
   }
   ```

### Option 2: Use native arm64 Python (requires native Minecraft Java)

If you can successfully run Minecraft with native arm64 Java, you can use a native arm64 venv:

```bash
# Ensure native arm64 Python is used
which python3  # Should be /usr/bin/python3 or /opt/homebrew/bin/python3

python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
```

## Validation

After recreating the venv, verify the architecture matches:

```bash
# The interpreter's architecture (x86_64 or arm64)
.venv/bin/python3 -c "import platform; print(platform.machine())"

# Whether the native packages load
.venv/bin/python3 -c "import blake3, xxhash, numpy; print('All packages loaded successfully')"
```

If you're using the `/dragonbackup setup` command, it will automatically detect and create the venv with the correct architecture as of the latest version.

## Why This Happens

macOS allows two architectures:
- **Native arm64**: Runs directly on Apple Silicon hardware
- **x86_64 under Rosetta 2**: Falls back to Intel emulation

When architectures mismatch, native compiled extensions (.so files) cannot be loaded by the other architecture's Python interpreter.
