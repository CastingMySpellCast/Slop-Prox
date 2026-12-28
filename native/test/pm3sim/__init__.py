# SPDX-License-Identifier: GPL-3.0-or-later
"""A simulated Proxmark3 RDV4 with cards on its antennas, for tests.

core.py holds the wire protocol and device state; every other module in this
package is imported automatically and registers command handlers and cards.
"""
import importlib
import pkgutil

from . import core

for _module in pkgutil.iter_modules(__path__):
    if _module.name != "core":
        importlib.import_module(f"{__name__}.{_module.name}")
