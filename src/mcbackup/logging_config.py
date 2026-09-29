"""
Logging configuration for mcbackup.

Provides file-based error logging for backup, restore, and validate commands.
"""

import logging
import sys
from datetime import datetime
from pathlib import Path
from typing import Optional


# Global logger instance
_logger: Optional[logging.Logger] = None
_log_file: Optional[Path] = None


class _ClosingFileHandler(logging.FileHandler):
    """Appends each record and closes the file again, so the log is never held open
    (open files cannot be deleted or moved on Windows)."""

    def emit(self, record: logging.LogRecord) -> None:
        super().emit(record)
        self.close()


def setup_logging(store_path: Path, command: str = "mcbackup") -> logging.Logger:
    """
    Set up logging to a file in the store directory.
    
    Creates a log file at: {store_path}/logs/{command}_{timestamp}.log
    
    Args:
        store_path: Path to the backup store directory
        command: Command name for the log file prefix
        
    Returns:
        Configured logger instance
    """
    global _logger, _log_file
    
    # Create logs directory
    log_dir = Path(store_path) / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    
    # Generate timestamped log filename
    timestamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    _log_file = log_dir / f"{command}_{timestamp}.log"
    
    # Create logger
    _logger = logging.getLogger("mcbackup")
    _logger.setLevel(logging.DEBUG)
    
    # Close and remove existing handlers (an open file handle blocks deleting the
    # log on Windows)
    close_logging()
    
    # File handler - all levels
    file_handler = _ClosingFileHandler(_log_file, mode='a', encoding='utf-8', delay=True)
    file_handler.setLevel(logging.DEBUG)
    file_format = logging.Formatter(
        '%(asctime)s [%(levelname)s] %(message)s',
        datefmt='%Y-%m-%d %H:%M:%S'
    )
    file_handler.setFormatter(file_format)
    _logger.addHandler(file_handler)
    
    return _logger


def close_logging() -> None:
    """Close the log file handlers set up by setup_logging()."""
    logger = logging.getLogger("mcbackup")
    for handler in list(logger.handlers):
        handler.close()
        logger.removeHandler(handler)


def get_logger() -> logging.Logger:
    """Get the current logger instance, or create a basic one if not set up."""
    global _logger
    if _logger is None:
        _logger = logging.getLogger("mcbackup")
        _logger.setLevel(logging.DEBUG)
        # Add a null handler to prevent "no handler" warnings
        if not _logger.handlers:
            _logger.addHandler(logging.NullHandler())
    return _logger


def get_log_file() -> Optional[Path]:
    """Get the current log file path."""
    return _log_file


def log_info(message: str) -> None:
    """Log an info message."""
    get_logger().info(message)


def log_warning(message: str) -> None:
    """Log a warning message."""
    get_logger().warning(message)


def log_error(message: str, exc_info: bool = False) -> None:
    """Log an error message, optionally with exception info."""
    get_logger().error(message, exc_info=exc_info)


def log_debug(message: str) -> None:
    """Log a debug message."""
    get_logger().debug(message)


def log_exception(message: str) -> None:
    """Log an error with full exception traceback."""
    get_logger().exception(message)


def log_command_start(command: str, **kwargs) -> None:
    """Log the start of a command with its arguments."""
    logger = get_logger()
    logger.info(f"=== {command.upper()} STARTED ===")
    for key, value in kwargs.items():
        logger.info(f"  {key}: {value}")


def log_command_end(command: str, success: bool, **stats) -> None:
    """Log the end of a command with summary stats."""
    logger = get_logger()
    status = "SUCCESS" if success else "FAILED"
    logger.info(f"=== {command.upper()} {status} ===")
    for key, value in stats.items():
        logger.info(f"  {key}: {value}")
    if _log_file:
        logger.info(f"Log file: {_log_file}")
