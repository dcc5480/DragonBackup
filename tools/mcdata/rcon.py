"""
Simple Minecraft RCON (Remote Console) client.

Implements the Source RCON protocol used by Minecraft servers.
See: https://wiki.vg/RCON
"""

import select
import socket
import struct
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
    # How long a command's reply is waited for before it is taken to be missing (see command).
    REPLY_WAIT = 2.0
    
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

        self._request_id += 1
        command_id = self._request_id
        self._send(command_id, self.PACKET_TYPE_COMMAND, cmd)
        if select.select([self._socket], [], [], self.REPLY_WAIT)[0]:
            return self._recv_packet()['body']
        # Some servers send no reply at all to some commands (Forge 1.20.6: /say, and commands
        # whose output comes later from another thread). A request of a type the server does
        # not handle always gets one, and a connection's requests are handled in order, so
        # whatever comes before that answer belongs to the command.
        self._request_id += 1
        marker = self._request_id
        self._send(marker, self.PACKET_TYPE_RESPONSE, '')
        body = []
        while True:
            packet = self._recv_packet()
            if packet['id'] == marker:
                return ''.join(body)
            if packet['id'] == command_id:
                body.append(packet['body'])
    
    def _send_packet(self, packet_type: int, body: str) -> dict:
        """Send a packet and receive the response."""
        self._request_id += 1
        self._send(self._request_id, packet_type, body)
        return self._recv_packet()

    def _send(self, request_id: int, packet_type: int, body: str) -> None:
        # Packet: length (4) + request_id (4) + type (4) + body + \0\0
        packet_data = struct.pack('<ii', request_id, packet_type) + body.encode('utf-8') + b'\x00\x00'
        self._socket.sendall(struct.pack('<i', len(packet_data)) + packet_data)
    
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

