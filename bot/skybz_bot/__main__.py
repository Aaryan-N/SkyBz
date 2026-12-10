"""Entry point:  python -m skybz_bot"""

import logging

from .bot import SkyBzBot
from .config import load


def main():
    settings = load()
    logging.basicConfig(level=settings.log_level, format="%(asctime)s %(levelname)-5s %(name)s: %(message)s")
    logging.getLogger("discord.http").setLevel(logging.WARNING)
    SkyBzBot(settings).run(settings.discord_token, log_handler=None)


if __name__ == "__main__":
    main()
