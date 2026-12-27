/* Minimal termcap compatibility shim for Android bionic.
 * Readline only requires these symbols at link time; tgetent() returning
 * failure makes readline use its built-in fallback terminal handling.
 */
#include <stddef.h>

char PC;
char *UP;
char *BC;
short ospeed;

int tgetent(char *bp, const char *name)
{
    (void)bp;
    (void)name;
    return -1;
}

int tgetflag(const char *id)
{
    (void)id;
    return 0;
}

int tgetnum(const char *id)
{
    (void)id;
    return -1;
}

char *tgetstr(const char *id, char **area)
{
    (void)id;
    (void)area;
    return NULL;
}

int tputs(const char *str, int affcnt, int (*putc_fn)(int))
{
    int count = 0;
    (void)affcnt;
    if (!str)
        return 0;
    while (*str)
    {
        if (putc_fn)
            putc_fn((unsigned char)*str);
        ++str;
        ++count;
    }
    return count;
}

char *tgoto(const char *cap, int col, int row)
{
    (void)cap;
    (void)col;
    (void)row;
    return "";
}
