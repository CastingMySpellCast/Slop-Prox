//-----------------------------------------------------------------------------
// Runs a program on a pseudo terminal and relays it over ordinary pipes.
//
// The Android app starts this with ProcessBuilder, which only offers pipes. The
// Proxmark3 client, its scripts and tools behave like they do on a desktop when
// they talk to a terminal: colors, line buffering, progress bars, interactive
// prompts, <Enter> to abort and Ctrl-C.
//
// usage: pm3pty [-n] [-c cols] [-r rows] -- program [args...]
//
// stdin  -> terminal input
// stdout <- terminal output
// -n turns terminal echo and line editing off: the app shows what it sends
//    itself and always sends whole lines, of any length.
// The exit status is the child's (128+signal when it was killed).
//
// Also reached through symlinks in the app's tools directory:
//   pm3, proxmark3   the client on the current port, like the desktop wrapper
//   dir              used by some Lua scripts
//
// SPDX-License-Identifier: GPL-3.0-or-later
//-----------------------------------------------------------------------------
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static pid_t child = -1;

static void forward_signal(int sig) {
    if (child > 0) {
        kill(-child, sig);
    }
}

static int write_all(int fd, const char *data, size_t len) {
    while (len > 0) {
        ssize_t n = write(fd, data, len);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            if (errno == EAGAIN) {
                struct pollfd p = {fd, POLLOUT, 0};
                poll(&p, 1, -1);
                continue;
            }
            return -1;
        }
        data += n;
        len -= (size_t)n;
    }
    return 0;
}

// keep is the parent's handle on the terminal: it stays open until the program
// has its own, or the master would see a hang up
static void child_main(const char *slave_name, int keep, char **argv) {
    if (setsid() < 0) {
        perror("pm3pty: setsid");
        _exit(126);
    }
    int slave = open(slave_name, O_RDWR);
    if (slave < 0) {
        perror("pm3pty: open slave");
        _exit(126);
    }
#ifdef TIOCSCTTY
    ioctl(slave, TIOCSCTTY, 0);
#endif
    if (keep > STDERR_FILENO) {
        close(keep);
    }
    dup2(slave, STDIN_FILENO);
    dup2(slave, STDOUT_FILENO);
    dup2(slave, STDERR_FILENO);
    if (slave > STDERR_FILENO) {
        close(slave);
    }
    signal(SIGINT, SIG_DFL);
    signal(SIGQUIT, SIG_DFL);
    signal(SIGTERM, SIG_DFL);
    signal(SIGHUP, SIG_DFL);
    signal(SIGPIPE, SIG_DFL);
    // an Android app's threads block SIGPIPE, SIGQUIT and SIGUSR1, and exec keeps
    // the mask: a pipeline in a `!` command would then never end by SIGPIPE
    sigset_t none;
    sigemptyset(&none);
    sigprocmask(SIG_SETMASK, &none, NULL);
    execv(argv[0], argv);
    fprintf(stderr, "pm3pty: cannot run %s: %s\n", argv[0], strerror(errno));
    _exit(127);
}

// Sets the window size and modes before the program starts, so that input which
// arrives early is not echoed or cut by the default line discipline
static void configure_terminal(int slave, int cols, int rows, int echo) {
    struct winsize ws = {0};
    ws.ws_col = (unsigned short)cols;
    ws.ws_row = (unsigned short)rows;
    ioctl(slave, TIOCSWINSZ, &ws);

    if (!echo) {
        struct termios tio;
        if (tcgetattr(slave, &tio) == 0) {
            // no line editing either: the app sends whole lines, and canonical
            // mode would cut long ones at 4095 bytes
            tio.c_lflag &= ~(tcflag_t)(ECHO | ECHOE | ECHOK | ECHONL | ICANON);
            tio.c_cc[VMIN] = 1;
            tio.c_cc[VTIME] = 0;
            tcsetattr(slave, TCSANOW, &tio);
        }
    }
}

// "pm3 -c ..." from a script or "!pm3": run the client on the port the app
// is bridging, PM3_PORT, unless a port is named or -o asks for none
static int client_shortcut(int argc, char **argv) {
    char client[PATH_MAX];
    const char *configured = getenv("PM3_CLIENT");
    if (configured != NULL && configured[0] != '\0') {
        snprintf(client, sizeof(client), "%s", configured);
    } else {
        ssize_t n = readlink("/proc/self/exe", client, sizeof(client) - 1);
        if (n < 0) {
            perror("pm3: cannot find the client");
            return 127;
        }
        client[n] = '\0';
        char *slash = strrchr(client, '/');
        size_t dir = slash ? (size_t)(slash - client) + 1 : 0;
        snprintf(client + dir, sizeof(client) - dir, "libpm3.so");
    }

    int has_port = 0;
    int offline = 0;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-p") == 0 || strcmp(argv[i], "--port") == 0) {
            has_port = 1;
        } else if (strcmp(argv[i], "-o") == 0 || strcmp(argv[i], "--offline") == 0) {
            offline = 1;
        }
    }

    const char *port = getenv("PM3_PORT");
    char **args = calloc((size_t)argc + 3, sizeof(char *));
    if (args == NULL) {
        return 127;
    }
    int n = 0;
    args[n++] = client;
    if (!has_port && !offline && port != NULL && port[0] != '\0') {
        args[n++] = "-p";
        args[n++] = (char *)port;
    }
    for (int i = 1; i < argc; i++) {
        // the desktop wrapper's option, the client does not know it
        if (strcmp(argv[i], "-o") != 0 && strcmp(argv[i], "--offline") != 0) {
            args[n++] = argv[i];
        }
    }
    execv(client, args);
    fprintf(stderr, "pm3: cannot run %s: %s\n", client, strerror(errno));
    free(args);
    return 127;
}

struct listed {
    char *path;
    struct timespec when;
};

static int newest_first(const void *a, const void *b) {
    const struct timespec *x = &((const struct listed *)a)->when;
    const struct timespec *y = &((const struct listed *)b)->when;
    if (x->tv_sec != y->tv_sec) {
        return x->tv_sec < y->tv_sec ? 1 : -1;
    }
    return x->tv_nsec < y->tv_nsec ? 1 : (x->tv_nsec > y->tv_nsec ? -1 : 0);
}

// `dir /b`, as Windows answers it with /o-d: the full path of each file, newest first
static int list_paths(const char *directory) {
    DIR *open_dir = opendir(directory);
    if (open_dir == NULL) {
        perror("dir");
        return 1;
    }
    struct listed *files = NULL;
    size_t count = 0, room = 0;
    const char *slash = directory[0] != '\0' && directory[strlen(directory) - 1] == '/' ? "" : "/";
    struct dirent *entry;
    while ((entry = readdir(open_dir)) != NULL) {
        char path[PATH_MAX];
        struct stat info;
        if (snprintf(path, sizeof(path), "%s%s%s", directory, slash, entry->d_name) >= (int)sizeof(path)
                || stat(path, &info) != 0 || !S_ISREG(info.st_mode)) {
            continue;
        }
        if (count == room) {
            room = room ? room * 2 : 64;
            struct listed *more = realloc(files, room * sizeof(*files));
            if (more == NULL) {
                break;
            }
            files = more;
        }
        files[count].path = strdup(path);
        files[count].when = info.st_mtim;
        if (files[count].path != NULL) {
            count++;
        }
    }
    closedir(open_dir);
    if (count > 0) {
        qsort(files, count, sizeof(*files), newest_first);
    }
    for (size_t i = 0; i < count; i++) {
        puts(files[i].path);
        free(files[i].path);
    }
    free(files);
    return count > 0 ? 0 : 1;
}

static int dir_shortcut(int argc, char **argv) {
    // the bare listing some scripts ask for, the other switches say no more than it does
    int bare = 0;
    const char *directory = ".";
    for (int i = 1; i < argc; i++) {
        struct stat info;
        if (strcmp(argv[i], "/b") == 0 || strncmp(argv[i], "/b/", 3) == 0) {
            bare = 1;
        } else if (stat(argv[i], &info) == 0 && S_ISDIR(info.st_mode)) {
            directory = argv[i];
        }
    }
    if (bare) {
        return list_paths(directory);
    }

    char **args = calloc((size_t)argc + 2, sizeof(char *));
    if (args == NULL) {
        return 127;
    }
    args[0] = "ls";
    args[1] = "-C";
    for (int i = 1; i < argc; i++) {
        args[i + 1] = argv[i];
    }
    execv("/system/bin/ls", args);
    execvp("ls", args);
    perror("dir");
    free(args);
    return 127;
}

int main(int argc, char **argv) {
    const char *name = strrchr(argv[0], '/');
    name = name ? name + 1 : argv[0];
    if (strcmp(name, "pm3") == 0 || strcmp(name, "proxmark3") == 0) {
        return client_shortcut(argc, argv);
    }
    if (strcmp(name, "dir") == 0) {
        return dir_shortcut(argc, argv);
    }

    int cols = 100, rows = 40, echo = 1;
    int i = 1;
    for (; i < argc; i++) {
        if (strcmp(argv[i], "-c") == 0 && i + 1 < argc) {
            cols = atoi(argv[++i]);
        } else if (strcmp(argv[i], "-r") == 0 && i + 1 < argc) {
            rows = atoi(argv[++i]);
        } else if (strcmp(argv[i], "-n") == 0) {
            echo = 0;
        } else if (strcmp(argv[i], "--") == 0) {
            i++;
            break;
        } else {
            break;
        }
    }
    if (i >= argc) {
        fprintf(stderr, "usage: pm3pty [-n] [-c cols] [-r rows] -- program [args...]\n");
        return 2;
    }

    int master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0) {
        perror("pm3pty: pseudo terminal");
        return 126;
    }
    const char *slave_name = ptsname(master);
    if (slave_name == NULL) {
        perror("pm3pty: ptsname");
        return 126;
    }

    signal(SIGPIPE, SIG_IGN);

    // the settings stay with the terminal while the master is open
    int slave = open(slave_name, O_RDWR | O_NOCTTY);
    if (slave < 0) {
        perror("pm3pty: open slave");
        return 126;
    }
    configure_terminal(slave, cols, rows, echo);

    child = fork();
    if (child < 0) {
        perror("pm3pty: fork");
        return 126;
    }
    if (child == 0) {
        close(master);
        child_main(slave_name, slave, &argv[i]);
    }
    close(slave);

    struct sigaction sa = {0};
    sa.sa_handler = forward_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);

    struct pollfd fds[2] = {
        {STDIN_FILENO, POLLIN, 0},
        {master, POLLIN, 0},
    };
    // input waits here while the terminal is full, so that output keeps flowing:
    // a blocking write would stall a program that prints and does not read
    fcntl(master, F_SETFL, fcntl(master, F_GETFL) | O_NONBLOCK);
    char input[8192];
    size_t pending = 0, sent = 0;
    int full = 0;

    char buf[8192];
    int status = 0;
    int exited = 0;

    for (;;) {
        fds[0].events = pending ? 0 : POLLIN;
        fds[1].events = (pending && !full) ? POLLIN | POLLOUT : POLLIN;
        int n = poll(fds, 2, exited ? 100 : (full ? 20 : 500));
        full = 0;
        if (n < 0 && errno != EINTR) {
            break;
        }
        int relayed = 0;
        if (n > 0 && (fds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t got = read(master, buf, sizeof(buf));
            if (got > 0) {
                if (write_all(STDOUT_FILENO, buf, (size_t)got) < 0) {
                    break; // the app went away
                }
                relayed = 1;
            } else if (got == 0 || (errno != EINTR && errno != EAGAIN)) {
                break; // every writer of the terminal has closed it
            }
        }
        // the app closed its end while the program was not taking input: poll would
        // report that over and over, and the session is over anyway
        if (n > 0 && pending && (fds[0].revents & (POLLHUP | POLLERR))) {
            pending = 0;
            fds[0].fd = -1;
            kill(-child, SIGHUP);
        }
        if (n > 0 && !pending && fds[0].fd >= 0 && (fds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t got = read(STDIN_FILENO, input, sizeof(input));
            if (got > 0) {
                pending = (size_t)got;
                sent = 0;
            } else if (got == 0 || (errno != EINTR && errno != EAGAIN)) {
                // the app closed our input: end the session
                fds[0].fd = -1;
                kill(-child, SIGHUP);
            }
        }
        if (pending) {
            ssize_t put = write(master, input + sent, pending);
            if (put > 0) {
                sent += (size_t)put;
                pending -= (size_t)put;
            } else if (put < 0 && errno != EINTR && errno != EAGAIN) {
                pending = 0;
            } else {
                full = 1;
            }
        }
        if (relayed) {
            continue; // drain before looking at the exit status
        }
        if (!exited) {
            pid_t w = waitpid(child, &status, WNOHANG);
            if (w == child) {
                exited = 1;
            }
        } else if (n == 0) {
            break; // child gone and the terminal stayed quiet
        }
    }

    if (!exited) {
        kill(-child, SIGHUP);
        for (int tries = 0; tries < 20; tries++) {
            if (waitpid(child, &status, WNOHANG) == child) {
                exited = 1;
                break;
            }
            usleep(50 * 1000);
        }
        if (!exited) {
            kill(-child, SIGKILL);
            waitpid(child, &status, 0);
        }
    }

    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    return 1;
}
