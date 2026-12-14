// SPDX-License-Identifier: GPL-3.0-or-later

// Times hand-offs between threads, the pattern of VoiceOver and speech synthesis: microseconds
// per round trip for a semaphore ping-pong, a dispatch_async with a semaphore wait (Swift's
// forced sync), a dispatch_sync to a serial queue, and a Mach message request and reply.
// `handoff N` sets the round trips per case (default 2000).
#include <dispatch/dispatch.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

static double now_us(void) {
  static mach_timebase_info_data_t tb;
  if (!tb.denom) mach_timebase_info(&tb);
  return (double)mach_absolute_time() * tb.numer / tb.denom / 1e3;
}

static int rounds = 2000;
static semaphore_t ping, pong;

static void* ponger(void* arg) {
  for (int i = 0; i < rounds; ++i) {
    semaphore_wait(ping);
    semaphore_signal(pong);
  }
  return arg;
}

struct msg {
  mach_msg_header_t h;
  int n;
  mach_msg_trailer_t t;
};
static mach_port_t server;

static void* replier(void* arg) {
  for (int i = 0; i < rounds; ++i) {
    struct msg m = {0};
    if (mach_msg(&m.h, MACH_RCV_MSG, 0, sizeof m, server, MACH_MSG_TIMEOUT_NONE, MACH_PORT_NULL)) return arg;
    mach_msg_header_t r = {0};
    r.msgh_bits = MACH_MSGH_BITS(MACH_MSGH_BITS_REMOTE(m.h.msgh_bits), 0);
    r.msgh_remote_port = m.h.msgh_remote_port;
    r.msgh_size = sizeof r;
    r.msgh_id = m.h.msgh_id + 100;
    mach_msg(&r, MACH_SEND_MSG, sizeof r, 0, MACH_PORT_NULL, MACH_MSG_TIMEOUT_NONE, MACH_PORT_NULL);
  }
  return arg;
}

static void report(const char* what, double t0) {
  double us = now_us() - t0;
  printf("%-34s %8.1f us per round trip (%d in %.0f ms)\n", what, us / rounds, rounds, us / 1000);
}

int main(int argc, char** argv) {
  if (argc > 1) rounds = atoi(argv[1]);
  mach_port_t task = mach_task_self();

  // getppid: the cost of one kernel entry, for scale.
  double t = now_us();
  for (int i = 0; i < rounds; ++i) getppid();
  report("getppid (one call)", t);

  semaphore_create(task, &ping, SYNC_POLICY_FIFO, 0);
  semaphore_create(task, &pong, SYNC_POLICY_FIFO, 0);
  pthread_t th;
  pthread_create(&th, NULL, ponger, NULL);
  t = now_us();
  for (int i = 0; i < rounds; ++i) {
    semaphore_signal(ping);
    semaphore_wait(pong);
  }
  report("semaphore ping-pong", t);
  pthread_join(th, NULL);

  // Forced sync: work to a queue, then wait for it on a semaphore.
  dispatch_queue_t q = dispatch_queue_create("handoff", DISPATCH_QUEUE_SERIAL);
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  t = now_us();
  for (int i = 0; i < rounds; ++i) {
    dispatch_async(q, ^{ dispatch_semaphore_signal(done); });
    dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
  }
  report("dispatch_async + semaphore wait", t);

  // The same on a global (cooperative-like) queue.
  dispatch_queue_t g = dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0);
  t = now_us();
  for (int i = 0; i < rounds; ++i) {
    dispatch_async(g, ^{ dispatch_semaphore_signal(done); });
    dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
  }
  report("global queue + semaphore wait", t);

  t = now_us();
  __block int sum = 0;
  for (int i = 0; i < rounds; ++i) dispatch_sync(q, ^{ sum++; });
  report("dispatch_sync (serial queue)", t);

  // Mach message request and reply between two threads.
  mach_port_allocate(task, MACH_PORT_RIGHT_RECEIVE, &server);
  mach_port_insert_right(task, server, server, MACH_MSG_TYPE_MAKE_SEND);
  mach_port_t reply;
  mach_port_allocate(task, MACH_PORT_RIGHT_RECEIVE, &reply);
  pthread_create(&th, NULL, replier, NULL);
  t = now_us();
  for (int i = 0; i < rounds; ++i) {
    struct msg m = {0};
    m.h.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_COPY_SEND, MACH_MSG_TYPE_MAKE_SEND_ONCE);
    m.h.msgh_remote_port = server;
    m.h.msgh_local_port = reply;
    m.h.msgh_size = sizeof m.h + sizeof m.n;
    m.h.msgh_id = 1;
    m.n = i;
    if (mach_msg(&m.h, MACH_SEND_MSG | MACH_RCV_MSG, m.h.msgh_size, sizeof m, reply, MACH_MSG_TIMEOUT_NONE,
                 MACH_PORT_NULL)) {
      printf("mach_msg failed at %d\n", i);
      break;
    }
  }
  report("mach_msg request + reply", t);
  pthread_join(th, NULL);
  printf("done\n");
  return 0;
}
