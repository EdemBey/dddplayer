// libtorrentshim.so: what Android 6 libc lacks and libtorrent4j 2.x needs (getifaddrs, freeifaddrs,
// __pwrite_chk; all API 24). Built with -z global and loaded before libtorrent4j only on API < 24,
// so the Android 6 linker finds these in its global group; on 7+ it is never loaded and libc answers.
#define _GNU_SOURCE
#include <errno.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

// One allocation per entry: freeifaddrs frees each node
struct node {
    struct ifaddrs ifa;
    struct sockaddr_storage addr, mask, brd;
    char name[IF_NAMESIZE];
};

static void set_addr(struct sockaddr_storage *ss, int family, const void *data, size_t len) {
    ss->ss_family = (sa_family_t) family;
    if (family == AF_INET) memcpy(&((struct sockaddr_in *) ss)->sin_addr, data, len < 4 ? len : 4);
    else memcpy(&((struct sockaddr_in6 *) ss)->sin6_addr, data, len < 16 ? len : 16);
}

static void set_mask(struct sockaddr_storage *ss, int family, int prefix) {
    unsigned char *p;
    int bytes;
    ss->ss_family = (sa_family_t) family;
    if (family == AF_INET) { p = (unsigned char *) &((struct sockaddr_in *) ss)->sin_addr; bytes = 4; }
    else { p = (unsigned char *) &((struct sockaddr_in6 *) ss)->sin6_addr; bytes = 16; }
    for (int i = 0; i < bytes; i++, prefix -= 8)
        p[i] = prefix >= 8 ? 0xff : prefix <= 0 ? 0 : (unsigned char) (0xff << (8 - prefix));
}

EXPORT void freeifaddrs(struct ifaddrs *list) {
    while (list) {
        struct ifaddrs *next = list->ifa_next;
        free(list);
        list = next;
    }
}

EXPORT int getifaddrs(struct ifaddrs **out) {
    *out = NULL;
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    if (fd < 0) return -1;
    int ctl = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    struct { struct nlmsghdr h; struct ifaddrmsg m; } req;
    memset(&req, 0, sizeof req);
    req.h.nlmsg_len = sizeof req;
    req.h.nlmsg_type = RTM_GETADDR;
    req.h.nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    req.h.nlmsg_seq = 1;
    req.m.ifa_family = AF_UNSPEC;
    struct ifaddrs *head = NULL, **tail = &head;
    int ok = send(fd, &req, sizeof req, 0) == (ssize_t) sizeof req, done = 0;
    char *buf = malloc(32768);
    if (!buf) ok = 0;
    while (ok && !done) {
        ssize_t n = recv(fd, buf, 32768, 0);
        if (n <= 0) { ok = 0; break; }
        for (struct nlmsghdr *h = (struct nlmsghdr *) buf; NLMSG_OK(h, (size_t) n); h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_type == NLMSG_DONE) { done = 1; break; }
            if (h->nlmsg_type == NLMSG_ERROR) { ok = 0; break; }
            if (h->nlmsg_type != RTM_NEWADDR) continue;
            struct ifaddrmsg *m = NLMSG_DATA(h);
            if (m->ifa_family != AF_INET && m->ifa_family != AF_INET6) continue;
            struct node *e = calloc(1, sizeof *e);
            if (!e) { ok = 0; break; }
            if_indextoname(m->ifa_index, e->name);
            e->ifa.ifa_name = e->name;
            const void *local = NULL, *address = NULL, *brd = NULL;
            size_t llen = 0, alen = 0, blen = 0;
            int len = (int) IFA_PAYLOAD(h);
            for (struct rtattr *a = IFA_RTA(m); RTA_OK(a, len); a = RTA_NEXT(a, len)) {
                if (a->rta_type == IFA_LOCAL) { local = RTA_DATA(a); llen = RTA_PAYLOAD(a); }
                else if (a->rta_type == IFA_ADDRESS) { address = RTA_DATA(a); alen = RTA_PAYLOAD(a); }
                else if (a->rta_type == IFA_BROADCAST) { brd = RTA_DATA(a); blen = RTA_PAYLOAD(a); }
            }
            // As bionic: IFA_LOCAL is the own address on point-to-point links, IFA_ADDRESS the peer
            if (!local) { local = address; llen = alen; }
            if (local) { set_addr(&e->addr, m->ifa_family, local, llen); e->ifa.ifa_addr = (struct sockaddr *) &e->addr; }
            set_mask(&e->mask, m->ifa_family, m->ifa_prefixlen);
            e->ifa.ifa_netmask = (struct sockaddr *) &e->mask;
            if (brd) { set_addr(&e->brd, m->ifa_family, brd, blen); e->ifa.ifa_broadaddr = (struct sockaddr *) &e->brd; }
            struct ifreq ifr;
            memset(&ifr, 0, sizeof ifr);
            strncpy(ifr.ifr_name, e->name, IF_NAMESIZE - 1);
            if (ctl >= 0 && ioctl(ctl, SIOCGIFFLAGS, &ifr) == 0) e->ifa.ifa_flags = (unsigned short) ifr.ifr_flags;
            *tail = &e->ifa;
            tail = &e->ifa.ifa_next;
        }
    }
    int err = errno;
    free(buf);
    close(fd);
    if (ctl >= 0) close(ctl);
    if (!ok) { freeifaddrs(head); errno = err ? err : EIO; return -1; }
    *out = head;
    return 0;
}

EXPORT ssize_t __pwrite_chk(int fd, const void *buf, size_t count, off_t offset, size_t buf_size) {
    if (count > buf_size) abort();
    return pwrite(fd, buf, count, offset);
}
