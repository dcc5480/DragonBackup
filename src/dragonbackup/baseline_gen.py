"""
Headless Minecraft server management for deterministic baseline chunk generation.

This module handles:
- Setting up temporary server directories with correct configuration
- Downloading server JARs matching client versions
- Starting/stopping headless Minecraft servers
- Generating chunks in canonical order via RCON
- Extracting generated region files as baseline data
"""

import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

from .chunk_ordering import ChunkOrderTracker, spiral_chunk_order, chunks_in_radius
from .rcon import RconClient, RconError, wait_for_rcon


# Mojang version manifest URL
VERSION_MANIFEST_URL = "https://launchermeta.mojang.com/mc/game/version_manifest.json"

# Default RCON configuration
DEFAULT_RCON_PORT = 25575
DEFAULT_RCON_PASSWORD = "dragonbackup_baseline"
# Use a non-standard server port to avoid conflicts with running servers
DEFAULT_SERVER_PORT = 25599

# Known server JAR URLs (fallback if manifest fetch fails)
KNOWN_SERVER_JARS = {
    "1.7.10": "https://launcher.mojang.com/v1/objects/952438ac4e01b4d115c5fc38f891710c4941df29/server.jar",
    "1.14.1": "https://piston-data.mojang.com/v1/objects/ed76d597a44c5266be2a7fcd77a8270f1f0bc118/server.jar",
    "1.21.11": "https://piston-data.mojang.com/v1/objects/64bb6d763bed0a9f1d632ec347938594144943ed/server.jar",
}


@dataclass
class ServerConfig:
    """Configuration for a headless Minecraft server instance."""
    # Path to the environment directory
    environment_dir: str
    # Minecraft version string (e.g., "1.14.1")
    minecraft_version: str
    # World seed for generation
    seed: str = ""
    # Whether this is a Forge/modded server
    is_forge: bool = False
    # Path to the Forge server JAR (if applicable)
    forge_jar: Optional[str] = None
    # Path to the vanilla server JAR
    server_jar: Optional[str] = None
    # Level type (DEFAULT, FLAT, BIOMESOP, etc.)
    level_type: str = "DEFAULT"
    # Whether to generate structures
    generate_structures: bool = True
    # Server port
    server_port: int = DEFAULT_SERVER_PORT
    # RCON port  
    rcon_port: int = DEFAULT_RCON_PORT
    # RCON password
    rcon_password: str = DEFAULT_RCON_PASSWORD
    # Java executable path
    java_path: str = "java"
    # JVM arguments
    jvm_args: List[str] = field(default_factory=lambda: ["-Xmx2G", "-Xms512M"])
    # Maximum time to wait for server startup (seconds)
    startup_timeout: float = 180.0
    # View distance (affects how many chunks generate around spawn)
    view_distance: int = 10


@dataclass
class BaselineResult:
    """Result of a baseline generation run."""
    # Path to the generated world directory
    world_dir: str
    # Ordered list of chunk coordinates that were generated
    chunk_order: List[Tuple[int, int]]
    # Number of region files produced
    region_count: int
    # Total generation time in seconds
    generation_time: float
    # Whether generation completed successfully
    success: bool
    # Error message if failed
    error: Optional[str] = None


def detect_environment(env_dir: str) -> ServerConfig:
    """
    Auto-detect server configuration from an environment directory.
    
    Examines the environment to determine:
    - Minecraft version
    - Whether it's Forge/modded
    - Level type and seed from existing worlds or server.properties
    
    Args:
        env_dir: Path to the environment directory
        
    Returns:
        ServerConfig with detected settings
    """
    env_path = Path(env_dir)
    config = ServerConfig(environment_dir=env_dir, minecraft_version="unknown")
    
    # Check if this is a server environment (has server.properties)
    server_props = env_path / "server.properties"
    if server_props.exists():
        props = _parse_server_properties(server_props)
        config.seed = props.get("level-seed", "")
        config.level_type = props.get("level-type", "DEFAULT")
        config.generate_structures = props.get("generate-structures", "true") == "true"
        config.view_distance = int(props.get("view-distance", "10"))
    
    # Check for Forge
    forge_jars = list(env_path.glob("forge-*.jar"))
    if forge_jars:
        config.is_forge = True
        config.forge_jar = str(forge_jars[0])
    
    # Check for vanilla server JAR
    vanilla_server = env_path / "minecraft_server.*.jar"
    server_jars = list(env_path.glob("minecraft_server.*.jar"))
    if server_jars:
        config.server_jar = str(server_jars[0])
    
    # Detect Minecraft version
    # Try bin/version.json first (client environment)
    version_json = env_path / "bin" / "version.json"
    if version_json.exists():
        try:
            with open(version_json) as f:
                # The file is one big line, parse the JSON
                data = json.load(f)
                config.minecraft_version = data.get("id", "unknown")
        except (json.JSONDecodeError, KeyError):
            pass
    
    # Try to detect version from server JAR filename
    if config.minecraft_version == "unknown" and server_jars:
        jar_name = server_jars[0].name
        # Pattern: minecraft_server.1.7.10.jar
        parts = jar_name.replace("minecraft_server.", "").replace(".jar", "")
        if parts:
            config.minecraft_version = parts
    
    # Try to detect version from forge JAR filename
    if config.minecraft_version == "unknown" and forge_jars:
        jar_name = forge_jars[0].name
        # Pattern: forge-1.7.10-10.13.4.1614-1.7.10-universal.jar
        parts = jar_name.split("-")
        if len(parts) >= 2:
            config.minecraft_version = parts[1]
    
    # Detect seed from existing worlds if not in server.properties
    if not config.seed:
        config.seed = _detect_seed_from_worlds(env_path)
    
    return config


def _parse_server_properties(path: Path) -> Dict[str, str]:
    """Parse a server.properties file into a dictionary."""
    props = {}
    with open(path) as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith('#') and '=' in line:
                key, _, value = line.partition('=')
                props[key.strip()] = value.strip()
    return props


def _detect_seed_from_worlds(env_path: Path) -> str:
    """Try to detect the world seed from existing world saves."""
    # Check saves/ directory
    saves_dir = env_path / "saves"
    if saves_dir.exists():
        for world_dir in saves_dir.iterdir():
            if world_dir.is_dir():
                seed = _read_seed_from_level_dat(world_dir / "level.dat")
                if seed:
                    return seed
    
    # Check world/ directory (server environment)
    world_dir = env_path / "world"
    if world_dir.exists() and world_dir.is_dir():
        seed = _read_seed_from_level_dat(world_dir / "level.dat")
        if seed:
            return seed
    
    return ""


def _read_seed_from_level_dat(level_dat_path: Path) -> str:
    """Read the world seed from a level.dat file."""
    if not level_dat_path.exists():
        return ""
    
    try:
        # Use our NBT parser
        from .nbt import parse_nbt
        with open(level_dat_path, 'rb') as f:
            data = f.read()
        _, nbt = parse_nbt(data, compressed=True)
        
        # Navigate to seed - structure varies by version
        # Pre-1.16: Data.RandomSeed
        # 1.16+: Data.WorldGenSettings.seed
        root = nbt.get('Data', nbt)
        
        # Try new format first
        wgs = root.get('WorldGenSettings', {})
        if 'seed' in wgs:
            return str(wgs['seed'])
        
        # Try old format
        if 'RandomSeed' in root:
            return str(root['RandomSeed'])
        
        return ""
    except Exception:
        return ""


def get_server_jar_url(version: str) -> Optional[str]:
    """
    Get the server JAR download URL for a Minecraft version.
    
    First checks known URLs, then queries Mojang's version manifest.
    
    Args:
        version: Minecraft version string (e.g., "1.14.1")
        
    Returns:
        URL string, or None if not found
    """
    # Check known URLs first
    if version in KNOWN_SERVER_JARS:
        return KNOWN_SERVER_JARS[version]
    
    # Query Mojang's version manifest
    try:
        with urllib.request.urlopen(VERSION_MANIFEST_URL, timeout=10) as response:
            manifest = json.loads(response.read())
        
        # Find the version entry
        version_entry = None
        for v in manifest.get("versions", []):
            if v["id"] == version:
                version_entry = v
                break
        
        if not version_entry:
            return None
        
        # Fetch version details
        with urllib.request.urlopen(version_entry["url"], timeout=10) as response:
            version_data = json.loads(response.read())
        
        return version_data.get("downloads", {}).get("server", {}).get("url")
    except Exception:
        return None


def download_server_jar(version: str, dest_path: str) -> bool:
    """
    Download the vanilla Minecraft server JAR for a given version.
    
    Args:
        version: Minecraft version string
        dest_path: Path to save the JAR file
        
    Returns:
        True if download succeeded
    """
    url = get_server_jar_url(version)
    if not url:
        print(f"ERROR: Could not find server JAR URL for version {version}")
        return False
    
    print(f"Downloading server JAR for {version}...")
    print(f"  URL: {url}")
    print(f"  Destination: {dest_path}")
    
    try:
        os.makedirs(os.path.dirname(dest_path) or '.', exist_ok=True)
        urllib.request.urlretrieve(url, dest_path)
        print(f"  Downloaded: {os.path.getsize(dest_path)} bytes")
        return True
    except Exception as e:
        print(f"  ERROR: Download failed: {e}")
        return False


def setup_baseline_server(config: ServerConfig, work_dir: str, 
                          world_name: str = "baseline_world") -> str:
    """
    Set up a temporary server directory for baseline generation.
    
    Creates a server directory with:
    - Server JAR (vanilla or Forge)
    - server.properties configured for deterministic generation
    - eula.txt (accepted)
    - Mods directory (if Forge)
    
    Args:
        config: Server configuration
        work_dir: Working directory for the server
        world_name: Name for the generated world
        
    Returns:
        Path to the server directory
    """
    server_dir = Path(work_dir)
    server_dir.mkdir(parents=True, exist_ok=True)
    
    env_path = Path(config.environment_dir)
    
    if config.is_forge and config.forge_jar:
        # Copy Forge JAR and vanilla server JAR
        forge_src = Path(config.forge_jar)
        if forge_src.exists():
            shutil.copy2(forge_src, server_dir / forge_src.name)
        
        if config.server_jar and Path(config.server_jar).exists():
            shutil.copy2(config.server_jar, server_dir / Path(config.server_jar).name)
        
        # Copy mods directory
        mods_src = env_path / "mods"
        mods_dst = server_dir / "mods"
        if mods_src.exists() and not mods_dst.exists():
            shutil.copytree(mods_src, mods_dst, symlinks=True)
        
        # Copy config directory
        config_src = env_path / "config"
        config_dst = server_dir / "config"
        if config_src.exists() and not config_dst.exists():
            shutil.copytree(config_src, config_dst, symlinks=True)
        
        # Copy libraries if present
        libs_src = env_path / "libraries"
        libs_dst = server_dir / "libraries"
        if libs_src.exists() and not libs_dst.exists():
            shutil.copytree(libs_src, libs_dst, symlinks=True)
    else:
        # Vanilla server - ensure we have the server JAR
        server_jar_path = server_dir / "server.jar"
        if config.server_jar and Path(config.server_jar).exists():
            shutil.copy2(config.server_jar, server_jar_path)
        elif not server_jar_path.exists():
            if not download_server_jar(config.minecraft_version, str(server_jar_path)):
                raise RuntimeError(f"Failed to obtain server JAR for {config.minecraft_version}")
    
    # Write server.properties (with minimal view-distance to reduce spawn chunk generation)
    _write_server_properties(server_dir / "server.properties", config, world_name)
    
    # Pre-create level.dat with gamerules set from tick 0
    # This prevents tick processing (random ticks, fire, liquid flow) during startup
    _precreate_level_dat(server_dir / world_name, config)
    
    # Accept EULA
    with open(server_dir / "eula.txt", 'w') as f:
        f.write("eula=true\n")
    
    return str(server_dir)


def _write_server_properties(path: Path, config: ServerConfig, world_name: str):
    """Write server.properties for deterministic baseline generation."""
    props = {
        # World settings
        "level-name": world_name,
        "level-seed": config.seed,
        "level-type": config.level_type,
        "generate-structures": str(config.generate_structures).lower(),
        "view-distance": "2",  # Minimal view-distance to reduce spawn chunk gen before RCON control
        
        # Server settings
        "server-port": str(config.server_port),
        "online-mode": "false",
        "max-players": "1",
        "spawn-protection": "0",
        "allow-nether": "true",
        "spawn-npcs": "false",
        "spawn-animals": "false",
        "spawn-monsters": "false",
        "difficulty": "0",  # Peaceful - no mob spawning
        "gamemode": "1",  # Creative
        "pvp": "false",
        "enable-command-block": "true",
        
        # RCON settings
        "enable-rcon": "true",
        "rcon.port": str(config.rcon_port),
        "rcon.password": config.rcon_password,
        
        # Performance / determinism settings
        "max-tick-time": "-1",  # Disable watchdog
        "network-compression-threshold": "-1",
        "snooper-enabled": "false",
    }
    
    with open(path, 'w') as f:
        f.write("#Minecraft server properties - baseline generation\n")
        for key, value in props.items():
            f.write(f"{key}={value}\n")


def _precreate_level_dat(world_dir: Path, config: ServerConfig):
    """
    Pre-create a level.dat with gamerules set to prevent tick processing.
    
    By writing the level.dat before the server starts, gamerules like
    randomTickSpeed=0 are active from the very first tick, preventing
    non-deterministic block updates during spawn chunk generation.
    
    The server will merge its own settings (from server.properties) with
    this pre-existing level.dat on first startup.
    """
    from .nbt import serialize_nbt
    
    world_dir.mkdir(parents=True, exist_ok=True)
    
    # Parse seed as long integer
    try:
        seed = int(config.seed) if config.seed else 0
    except ValueError:
        # String seed - hash it like Minecraft does
        seed = hash(config.seed) & 0xFFFFFFFFFFFFFFFF
        if seed >= 0x8000000000000000:
            seed -= 0x10000000000000000
    
    # GameRules - all stored as strings in NBT
    game_rules = {
        "randomTickSpeed": "0",
        "doFireTick": "false",
        "doMobSpawning": "false",
        "doDaylightCycle": "false",
        "doTileDrops": "false",
        "doWeatherCycle": "false",
        "doEntityDrops": "false",
        "mobGriefing": "false",
        "naturalRegeneration": "false",
        "doInsomnia": "false",
        "doPatrolSpawning": "false",
        "doTraderSpawning": "false",
    }
    
    # Build minimal level.dat structure
    # The server will fill in missing fields on startup
    level_data = {
        'Data': {
            'RandomSeed': seed,
            'GameRules': game_rules,
            'GameType': 1,  # Creative
            'Difficulty': 0,  # Peaceful
            'DifficultyLocked': 1,
            'hardcore': 0,
            'allowCommands': 1,
            'initialized': 1,
            'version': 19133,  # Anvil format
            'LevelName': world_dir.name,
            'generatorName': config.level_type.lower() if config.level_type != "BIOMESOP" else "BIOMESOP",
            'MapFeatures': 1 if config.generate_structures else 0,
            'SpawnX': 0,
            'SpawnY': 64,
            'SpawnZ': 0,
            'Time': 0,
            'DayTime': 6000,  # Noon - consistent lighting
            'LastPlayed': 0,
            'raining': 0,
            'thundering': 0,
            'rainTime': 999999999,
            'thunderTime': 999999999,
        }
    }
    
    # Serialize and write
    nbt_bytes = serialize_nbt('', level_data, compress=True, compression_type='gzip')
    
    level_dat_path = world_dir / "level.dat"
    with open(level_dat_path, 'wb') as f:
        f.write(nbt_bytes)
    
    print(f"  Pre-created level.dat with determinism gamerules at {level_dat_path}")


class HeadlessServer:
    """
    Manages a headless Minecraft server process.
    
    Handles starting, monitoring, commanding (via RCON), and stopping
    the server process.
    """
    
    def __init__(self, config: ServerConfig, server_dir: str):
        self.config = config
        self.server_dir = server_dir
        self.process: Optional[subprocess.Popen] = None
        self.rcon: Optional[RconClient] = None
        self._log_file = None
    
    def start(self) -> bool:
        """
        Start the Minecraft server process.
        
        Returns:
            True if the server started successfully
        """
        # Build the command
        cmd = self._build_command()
        print(f"Starting server: {' '.join(cmd)}")
        print(f"  Working directory: {self.server_dir}")
        
        # Open log file
        log_path = os.path.join(self.server_dir, "baseline_gen.log")
        self._log_file = open(log_path, 'w')
        
        try:
            self.process = subprocess.Popen(
                cmd,
                cwd=self.server_dir,
                stdin=subprocess.PIPE,
                stdout=self._log_file,
                stderr=subprocess.STDOUT,
                text=True
            )
            print(f"  Server PID: {self.process.pid}")
            return True
        except Exception as e:
            print(f"  ERROR: Failed to start server: {e}")
            return False
    
    def wait_for_ready(self, timeout: Optional[float] = None) -> bool:
        """
        Wait for the server to finish loading and become RCON-accessible.
        
        Args:
            timeout: Maximum time to wait (uses config.startup_timeout if None)
            
        Returns:
            True if the server is ready
        """
        if timeout is None:
            timeout = self.config.startup_timeout
        
        print(f"Waiting for server to become ready (timeout: {timeout}s)...")
        
        try:
            self.rcon = wait_for_rcon(
                host='localhost',
                port=self.config.rcon_port,
                password=self.config.rcon_password,
                timeout=timeout,
                retry_interval=3.0
            )
            print("  Server is ready! RCON connected.")
            return True
        except RconError as e:
            print(f"  ERROR: Server not ready: {e}")
            return False
    
    def command(self, cmd: str) -> str:
        """Send a command to the server via RCON."""
        if not self.rcon:
            raise RuntimeError("RCON not connected")
        return self.rcon.command(cmd)
    
    def stop(self, save_first: bool = True):
        """
        Stop the server gracefully.
        
        Args:
            save_first: Whether to save the world before stopping
        """
        print("Stopping server...")
        
        stop_sent = False
        
        if self.rcon:
            try:
                if save_first:
                    print("  Saving world...")
                    self.rcon.command("save-all")
                    time.sleep(3)  # Wait for save to complete
                
                print("  Sending stop command via RCON...")
                self.rcon.command("stop")
                stop_sent = True
            except (RconError, TimeoutError, OSError):
                print("  RCON command failed, will use stdin fallback")
            
            try:
                self.rcon.disconnect()
            except Exception:
                pass
            self.rcon = None
        
        if self.process:
            if not stop_sent and self.process.stdin:
                try:
                    print("  Sending stop command via stdin...")
                    self.process.stdin.write("stop\n")
                    self.process.stdin.flush()
                    stop_sent = True
                except (BrokenPipeError, OSError):
                    pass
            
            try:
                # Wait for graceful shutdown
                self.process.wait(timeout=60)
                print(f"  Server stopped (exit code: {self.process.returncode})")
            except subprocess.TimeoutExpired:
                print("  Server didn't stop gracefully, terminating...")
                self.process.terminate()
                try:
                    self.process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=5)
            self.process = None
        
        if self._log_file:
            self._log_file.close()
            self._log_file = None
    
    def is_running(self) -> bool:
        """Check if the server process is still running."""
        return self.process is not None and self.process.poll() is None
    
    def _build_command(self) -> List[str]:
        """Build the Java command to launch the server."""
        cmd = [self.config.java_path]
        cmd.extend(self.config.jvm_args)
        
        # Force single-threaded chunk generation for determinism
        # MC 1.14+ uses worker threads = max(1, availableProcessors - 1)
        # These flags force the JVM to report 1 available processor,
        # which makes MC use exactly 1 worker thread
        cmd.extend([
            "-XX:ActiveProcessorCount=1",    # Force JVM to see 1 CPU
            "-Dio.netty.eventLoopThreads=1", # Limit Netty threads
        ])
        
        if self.config.is_forge and self.config.forge_jar:
            forge_name = Path(self.config.forge_jar).name
            cmd.extend(["-Dfml.queryResult=confirm", "-jar", forge_name, "nogui"])
        else:
            cmd.extend(["-jar", "server.jar", "nogui"])
        
        return cmd


def generate_baseline(config: ServerConfig,
                      work_dir: str,
                      chunk_coords: Optional[List[Tuple[int, int]]] = None,
                      radius_chunks: int = 12,
                      world_name: str = "baseline_world") -> BaselineResult:
    """
    Generate a baseline world by running a headless Minecraft server.
    
    This is the main entry point for baseline generation. It:
    1. Sets up a temporary server directory
    2. Starts the server
    3. Waits for it to finish loading (spawn chunks auto-generate)
    4. Optionally generates additional chunks via /forceload (1.13+)
    5. Saves and shuts down the server
    6. Returns the path to the generated world
    
    Args:
        config: Server configuration
        work_dir: Working directory for the server
        chunk_coords: Specific chunks to generate (if None, uses spiral from spawn)
        radius_chunks: Radius for spiral generation if chunk_coords is None
        world_name: Name for the generated world
        
    Returns:
        BaselineResult with generation details
    """
    start_time = time.time()
    
    # Set up server directory
    print("=" * 60)
    print("Baseline Generation")
    print("=" * 60)
    print(f"  Environment: {config.environment_dir}")
    print(f"  Version: {config.minecraft_version}")
    print(f"  Seed: {config.seed or '(random)'}")
    print(f"  Forge: {config.is_forge}")
    print(f"  Level type: {config.level_type}")
    
    try:
        server_dir = setup_baseline_server(config, work_dir, world_name)
    except Exception as e:
        return BaselineResult(
            world_dir="", chunk_order=[], region_count=0,
            generation_time=time.time() - start_time,
            success=False, error=f"Setup failed: {e}"
        )
    
    # Generate chunk order if not provided
    if chunk_coords is None:
        chunk_coords = spiral_chunk_order(0, 0, radius_chunks)
    
    # Start server
    server = HeadlessServer(config, server_dir)
    
    if not server.start():
        return BaselineResult(
            world_dir="", chunk_order=[], region_count=0,
            generation_time=time.time() - start_time,
            success=False, error="Failed to start server"
        )
    
    try:
        # Wait for server to be ready
        if not server.wait_for_ready():
            server.stop(save_first=False)
            return BaselineResult(
                world_dir="", chunk_order=[], region_count=0,
                generation_time=time.time() - start_time,
                success=False, error="Server failed to become ready"
            )
        
        # At this point, spawn chunks have been generated automatically.
        # Apply gamerules to prevent tick processing during chunk generation.
        # This reduces non-determinism from random ticks, liquid flow, etc.
        
        version_parts = config.minecraft_version.split(".")
        major_minor = float(f"{version_parts[0]}.{version_parts[1]}") if len(version_parts) >= 2 else 0
        
        _apply_determinism_gamerules(server, major_minor)
        
        # For 1.13+, we can use /forceload to generate additional chunks.
        # For older versions, we rely on the spawn chunk radius.
        
        generated_chunks = []
        
        if major_minor >= 1.13:
            # Use /forceload for precise chunk generation
            print(f"\nGenerating {len(chunk_coords)} chunks via /forceload...")
            generated_chunks = _generate_chunks_forceload(server, chunk_coords)
        else:
            # For older versions, rely on spawn chunks
            # The server auto-generates chunks within view-distance of spawn
            print(f"\nOlder version ({config.minecraft_version}) - relying on spawn chunk generation")
            print(f"  View distance: {config.view_distance}")
            spawn_radius = config.view_distance + 1  # Slight buffer
            generated_chunks = [c for c in chunk_coords 
                              if abs(c[0]) <= spawn_radius and abs(c[1]) <= spawn_radius]
            # Give the server time to finish generating
            time.sleep(5)
        
        # Save and stop
        server.stop(save_first=True)
        
        # Count region files
        world_dir = os.path.join(server_dir, world_name)
        region_count = _count_region_files(world_dir)
        
        generation_time = time.time() - start_time
        
        print(f"\nBaseline generation complete!")
        print(f"  World directory: {world_dir}")
        print(f"  Chunks generated: {len(generated_chunks)}")
        print(f"  Region files: {region_count}")
        print(f"  Time: {generation_time:.1f}s")
        
        return BaselineResult(
            world_dir=world_dir,
            chunk_order=generated_chunks,
            region_count=region_count,
            generation_time=generation_time,
            success=True
        )
        
    except Exception as e:
        server.stop(save_first=False)
        return BaselineResult(
            world_dir="", chunk_order=[], region_count=0,
            generation_time=time.time() - start_time,
            success=False, error=str(e)
        )


def _apply_determinism_gamerules(server: HeadlessServer, major_minor: float):
    """
    Apply gamerules to minimize non-determinism during chunk generation.
    
    These gamerules prevent tick-based processing that causes differences
    between generation runs (random ticks, fire spread, liquid flow, etc.).
    
    Compatible across Minecraft versions:
    - randomTickSpeed: 1.0+ (controls crop growth, leaf decay, etc.)
    - doFireTick: 1.0+ (fire spread)
    - doMobSpawning: 1.0+ (natural mob spawning)
    - doWeatherCycle: 1.11+ (weather changes)
    - doDaylightCycle: 1.0+ (time progression)
    - doTileDrops: 1.0+ (block drops)
    """
    print("\nApplying determinism gamerules...")
    
    # Core gamerules available in all versions
    gamerules = [
        ("randomTickSpeed", "0"),      # Prevent random ticks (crop growth, leaf decay, etc.)
        ("doFireTick", "false"),        # Prevent fire spread
        ("doMobSpawning", "false"),     # Prevent mob spawning
        ("doDaylightCycle", "false"),   # Freeze time
        ("doTileDrops", "false"),       # Prevent block drops
    ]
    
    # Version-specific gamerules
    if major_minor >= 1.11:
        gamerules.append(("doWeatherCycle", "false"))
    
    for rule, value in gamerules:
        try:
            response = server.command(f"gamerule {rule} {value}")
            print(f"  {rule} = {value}: {response.strip()}")
        except (RconError, TimeoutError, OSError) as e:
            print(f"  WARNING: Failed to set {rule}: {e}")
    
    # Small delay to let gamerules take effect before any tick processing
    time.sleep(1)


def _generate_chunks_forceload(server: HeadlessServer,
                                chunk_coords: List[Tuple[int, int]],
                                batch_size: int = 10) -> List[Tuple[int, int]]:
    """
    Generate chunks using /forceload command (Minecraft 1.13+).
    
    Chunks are loaded in batches to avoid overwhelming the server.
    Uses small batches with generous waits to work with single-threaded
    servers where RCON shares the thread with chunk generation.
    
    Args:
        server: Connected HeadlessServer instance
        chunk_coords: Ordered list of chunk coordinates to generate
        batch_size: Number of chunks to load per batch
        
    Returns:
        List of successfully generated chunk coordinates
    """
    generated = []
    total = len(chunk_coords)
    
    for i in range(0, total, batch_size):
        batch = chunk_coords[i:i + batch_size]
        batch_num = i // batch_size + 1
        total_batches = (total + batch_size - 1) // batch_size
        
        print(f"  Batch {batch_num}/{total_batches}: loading {len(batch)} chunks...")
        
        # Force-load each chunk in the batch
        for cx, cz in batch:
            # /forceload uses block coordinates, not chunk coordinates
            bx = cx * 16
            bz = cz * 16
            try:
                server.command(f"forceload add {bx} {bz}")
            except (RconError, TimeoutError, OSError) as e:
                print(f"    WARNING: Failed to forceload ({cx}, {cz}): {e}")
                # Wait and retry once — the server may be busy generating
                time.sleep(10)
                try:
                    server.command(f"forceload add {bx} {bz}")
                except (RconError, TimeoutError, OSError):
                    print(f"    SKIPPED: ({cx}, {cz})")
                    continue
            generated.append((cx, cz))
        
        # Wait for chunks to generate
        # Single-threaded servers need more time per batch
        time.sleep(10)
        
        # Remove force-loading (chunks stay generated in region files)
        for cx, cz in batch:
            bx = cx * 16
            bz = cz * 16
            try:
                server.command(f"forceload remove {bx} {bz}")
            except (RconError, TimeoutError, OSError):
                pass
        
        # Periodic save every 3 batches
        if batch_num % 3 == 0:
            try:
                server.command("save-all flush")
                time.sleep(3)
            except (RconError, TimeoutError, OSError):
                pass
    
    # Final save after all chunks are loaded
    try:
        server.command("save-all flush")
        time.sleep(5)
    except (RconError, TimeoutError, OSError):
        pass
    
    return generated


def _count_region_files(world_dir: str) -> int:
    """Count the total number of .mca region files in a world directory."""
    count = 0
    world_path = Path(world_dir)
    if world_path.exists():
        for mca in world_path.rglob("*.mca"):
            count += 1
    return count
