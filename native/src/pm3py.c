//-----------------------------------------------------------------------------
// The phone's `python3`: a desktop has one for `!python3 script.py` and for the
// helper scripts of the tools directory, Android only has the library the
// client embeds. PYTHONHOME and LD_LIBRARY_PATH say where that is.
//
// SPDX-License-Identifier: GPL-3.0-or-later
//-----------------------------------------------------------------------------
#include <Python.h>

int main(int argc, char **argv) {
    return Py_BytesMain(argc, argv);
}
