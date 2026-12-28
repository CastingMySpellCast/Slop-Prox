//-----------------------------------------------------------------------------
// The python3 of the app's tools directory: the bundled CPython, for
// "!python3 tools/x.py" and for tools run outside the client.
//
// The tools of the desktop source tree are installed flat in PM3_SHARE_DIR, and
// the app runs in the user's directory. So a script path that does not exist
// there is looked up in the share directory: "tools/mfc/x.py" and "tools/x.py"
// are $PM3_SHARE_DIR/tools/x.py, "pyscripts/x.py" is under it as named.
//
// SPDX-License-Identifier: GPL-3.0-or-later
//-----------------------------------------------------------------------------
#define PY_SSIZE_T_CLEAN
#include <Python.h>

#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// index of the script among the interpreter's arguments, 0 when there is none
static int script_argument(int argc, char **argv) {
    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (strcmp(arg, "--") == 0) {
            return (i + 1 < argc) ? i + 1 : 0;
        }
        if (arg[0] != '-') {
            return i;
        }
        if (arg[1] == '\0') {
            return 0; // "-": the program comes from stdin
        }
        if (arg[1] == '-') {
            if (strcmp(arg, "--check-hash-based-pycs") == 0) {
                i++;
            }
            continue;
        }
        // short options, possibly several in one, as in -Ic
        for (const char *option = arg + 1; *option != '\0'; option++) {
            if (*option == 'c' || *option == 'm') {
                return 0; // no script file
            }
            if (*option == 'W' || *option == 'X') {
                if (option[1] == '\0') {
                    i++; // the value is the next argument
                }
                break; // or the rest of this one
            }
        }
    }
    return 0;
}

int main(int argc, char **argv) {
    static char path[PATH_MAX];
    const char *share = getenv("PM3_SHARE_DIR");
    int i = script_argument(argc, argv);

    if (i > 0 && share != NULL && argv[i][0] != '/' && access(argv[i], F_OK) != 0) {
        const char *name = argv[i];
        while (strncmp(name, "./", 2) == 0) {
            name += 2;
        }
        const char *slash = strrchr(name, '/');
        if (strncmp(name, "tools/", 6) == 0) {
            snprintf(path, sizeof(path), "%s/tools/%s", share, slash + 1);
        } else if (slash == NULL) {
            snprintf(path, sizeof(path), "%s/tools/%s", share, name);
        } else {
            snprintf(path, sizeof(path), "%s/%s", share, name);
        }
        if (access(path, F_OK) == 0) {
            argv[i] = path;
        }
    }
    return Py_BytesMain(argc, argv);
}
