"""
Simple Minecraft RCON (Remote Console) client.

Implements the Source RCON protocol used by Minecraft servers.
See: https://wiki.vg/RCON
"""

import socket
import struct
import time
from typing import Optional


class RconError(Exception):
    """Base exception for RCON errors."""
    pass


class RconAuthError(RconError):
    """Authentication failed."""
    pass


class RconClient:
    """
    RCON client for communicating with a Minecraft server.
    
    Usage:
        with RconClient('localhost', 25575, 'password') as rcon:
            response = rcon.command('/list')
            print(response)
    """
    
    PACKET_TYPE_COMMAND = 2
    PACKET_TYPE_AUTH = 3
    PACKET_TYPE_RESPONSE = 0
    PACKET_TYPE_AUTH_RESPONSE = 2
    
    def __init__(self, host: str = 'localhost', port: int = 25575, 
                 password: str = '', timeout: float = 60.0):
        self.host = host
        self.port = port
        self.password = password
        self.timeout = timeout
        self._socket: Optional[socket.socket] = None
        self._request_id = 0
    
    def __enter__(self):
        self.connect()
        return self
    
    def __exit__(self, exc_type, exc_val, exc_tb):
        self.disconnect()
        return False
    
    def connect(self):
        """Connect to the RCON server and authenticate."""
        self._socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._socket.settimeout(self.timeout)
        self._socket.connect((self.host, self.port))
        
        # Authenticate
        response = self._send_packet(self.PACKET_TYPE_AUTH, self.password)
        if response['id'] == -1:
            raise RconAuthError("RCON authentication failed")
    
    def disconnect(self):
        """Close the RCON connection."""
        if self._socket:
            try:
                self._socket.close()
            except Exception:
                pass
            self._socket = None
    
    def command(self, cmd: str) -> str:
        """
        Send a command to the server and return the response.
        
        Args:
            cmd: The command string (without leading /)
            
        Returns:
            The server's response string
        """
        if not self._socket:
            raise RconError("Not connected")
        
        response = self._send_packet(self.PACKET_TYPE_COMMAND, cmd)
        return response['body']
    
    def _send_packet(self, packet_type: int, body: str) -> dict:
        """Send a packet and receive the response."""
        self._request_id += 1
        request_id = self._request_id
        
        # Build packet: length (4) + request_id (4) + type (4) + body + \0\0
        body_bytes = body.encode('utf-8')
        packet_data = struct.pack('<ii', request_id, packet_type) + body_bytes + b'\x00\x00'
        packet = struct.pack('<i', len(packet_data)) + packet_data
        
        self._socket.sendall(packet)
        
        # Receive response
        return self._recv_packet()
    
    def _recv_packet(self) -> dict:
        """Receive a single packet from the server."""
        # Read packet length (4 bytes)
        length_data = self._recv_exact(4)
        length = struct.unpack('<i', length_data)[0]
        
        # Read packet body
        data = self._recv_exact(length)
        
        request_id = struct.unpack('<i', data[0:4])[0]
        packet_type = struct.unpack('<i', data[4:8])[0]
        body = data[8:-2].decode('utf-8', errors='replace')
        
        return {
            'id': request_id,
            'type': packet_type,
            'body': body
        }
    
    def _recv_exact(self, num_bytes: int) -> bytes:
        """Receive exactly num_bytes from the socket."""
        data = b''
        while len(data) < num_bytes:
            chunk = self._socket.recv(num_bytes - len(data))
            if not chunk:
                raise RconError("Connection closed")
            data += chunk
        return data


def wait_for_rcon(host: str = 'localhost', port: int = 25575,
                  password: str = '', timeout: float = 120.0,
                  retry_interval: float = 2.0) -> RconClient:
    """
    Wait for the RCON server to become available and return a connected client.
    
    Useful when starting a server and waiting for it to finish loading.
    
    Args:
        host: Server host
        port: RCON port
        password: RCON password
        timeout: Maximum time to wait in seconds
        retry_interval: Time between connection attempts
        
    Returns:
        Connected RconClient
        
    Raises:
        RconError: If timeout is exceeded
    """
    start_time = time.time()
    last_error = None
    
    while time.time() - start_time < timeout:
        try:
            client = RconClient(host, port, password, timeout=5.0)
            client.connect()
            return client
        except (ConnectionRefusedError, socket.timeout, OSError, RconError) as e:
            last_error = e
            time.sleep(retry_interval)
    
    raise RconError(f"RCON server not available after {timeout}s: {last_error}")
