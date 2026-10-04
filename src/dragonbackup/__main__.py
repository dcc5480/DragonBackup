"""Entry point for running dragonbackup as a module: python -m dragonbackup"""

from .cli import main
import sys

if __name__ == '__main__':
    sys.exit(main())
