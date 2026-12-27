#ifndef CRASH_HANDLER_H
#define CRASH_HANDLER_H

/* on a fatal signal, writes what and where to fd, then lets the system handle it as usual.
 * android keeps no readable record of native crashes for the app itself before api 31 */
void crash_handler_install(int fd);

#endif  // CRASH_HANDLER_H
