"""
Logging configuration for dragonbackup.

Every command appends to one log per month in the store, {store}/logs/dragonbackup-YYYY-MM.log
(the Java engine uses the same layout). Earlier months are compressed into
dragonbackup-YYYY-MM.log.gz, together with per-command logs from older versions, so frequent
backups cost a few hundred bytes of log each rather than a file (and a disk block) per run.
"""

import gzip
import logging
import os
import re
import shutil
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


_MONTHLY = re.compile(r'dragonbackup-(\d{4}-\d{2})\.log')
_PER_COMMAND = re.compile(r'.+_(\d{4})(\d{2})\d{2}_\d{6}\.log')


def log_month(file_name: str) -> Optional[str]:
    """Month (YYYY-MM) of a plain log file in logs/, or None for other files."""
    match = _MONTHLY.fullmatch(file_name)
    if match:
        return match.group(1)
    match = _PER_COMMAND.fullmatch(file_name)
    return f'{match.group(1)}-{match.group(2)}' if match else None


def archive_logs(log_dir: Path, current_month: str) -> None:
    """Compress the plain logs of months before current_month into one gzip file per month.

    The archive is rewritten through a temporary file and renamed into place before the
    plain logs are deleted, so an interrupted run loses nothing; two processes doing this
    at once write the same content.
    """
    by_month: dict[str, list[Path]] = {}
    for path in log_dir.glob('*.log'):
        month = log_month(path.name)
        if month is not None and month < current_month and path.is_file():
            by_month.setdefault(month, []).append(path)
    for month, sources in sorted(by_month.items()):
        sources.sort(key=lambda p: p.name)
        archive = log_dir / f'dragonbackup-{month}.log.gz'
        temp = log_dir / f'{archive.name}.tmp{os.getpid()}'
        with gzip.open(temp, 'wb') as out:
            if archive.exists():
                with gzip.open(archive, 'rb') as existing:
                    shutil.copyfileobj(existing, out)
            for source in sources:
                if not _MONTHLY.fullmatch(source.name):
                    out.write(f'### {source.name}{os.linesep}'.encode('utf-8'))
                with open(source, 'rb') as handle:
                    shutil.copyfileobj(handle, out)
        os.replace(temp, archive)
        for source in sources:
            source.unlink(missing_ok=True)


def setup_logging(store_path: Path, command: str = "dragonbackup") -> logging.Logger:
    """
    Set up logging to this month's log in the store directory,
    {store_path}/logs/dragonbackup-YYYY-MM.log, and compress the logs of earlier months.

    Args:
        store_path: Path to the backup store directory
        command: Command name written on each line

    Returns:
        Configured logger instance
    """
    global _logger, _log_file
    
    # Create logs directory
    log_dir = Path(store_path) / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    
    month = datetime.now().strftime("%Y-%m")
    _log_file = log_dir / f"dragonbackup-{month}.log"
    try:
        archive_logs(log_dir, month)
    except (OSError, EOFError):
        pass  # an old log that cannot be compressed now is tried again next time
    
    # Create logger
    _logger = logging.getLogger("dragonbackup")
    _logger.setLevel(logging.DEBUG)
    
    # Close and remove existing handlers (an open file handle blocks deleting the
    # log on Windows)
    close_logging()
    
    # File handler - all levels
    file_handler = _ClosingFileHandler(_log_file, mode='a', encoding='utf-8', delay=True)
    file_handler.setLevel(logging.DEBUG)
    file_format = logging.Formatter(
        f'%(asctime)s [%(levelname)s] [{command} {os.getpid()}] %(message)s',
        datefmt='%Y-%m-%d %H:%M:%S'
    )
    file_handler.setFormatter(file_format)
    _logger.addHandler(file_handler)
    
    return _logger


def close_logging() -> None:
    """Close the log file handlers set up by setup_logging()."""
    logger = logging.getLogger("dragonbackup")
    for handler in list(logger.handlers):
        handler.close()
        logger.removeHandler(handler)


def get_logger() -> logging.Logger:
    """Get the current logger instance, or create a basic one if not set up."""
    global _logger
    if _logger is None:
        _logger = logging.getLogger("dragonbackup")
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
