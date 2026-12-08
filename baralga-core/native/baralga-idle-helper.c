/*
 * baralga-idle-helper: minimal Wayland client that reports session idle
 * state using the ext_idle_notifier_v1 protocol (supported by KDE KWin).
 *
 * Protocol bindings for ext-idle-notify-v1 are written by hand because the
 * protocol XML is not shipped with libwayland-client.
 *
 * Output protocol (stdout, one event per line):
 *   IDLE <unix_ms>   - session went idle; value is the approximate idle
 *                      start time (event time minus the 1s notification
 *                      timeout)
 *   ACTIVE           - session activity resumed
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <wayland-client.h>
#include <wayland-client-protocol.h>

/* Opaque type for the notification object */
struct ext_idle_notification_v1;

struct ext_idle_notification_v1_listener {
	void (*idled)(void *data, struct ext_idle_notification_v1 *n);
	void (*resumed)(void *data, struct ext_idle_notification_v1 *n);
};

/* Hand-written wl_interface definitions for ext-idle-notify-v1.
 * Signatures follow the wayland-scanner wire format:
 *   get_idle_notification(uint idle_timeout, object seat, new_id id) -> "uon"
 *   destroy() -> ""
 *   events: idled "", resumed ""
 */
static const struct wl_interface *empty_types[] = { NULL };

static const struct wl_interface * const seat_types[] = {
	NULL, NULL, &wl_seat_interface
};

static const struct wl_message ext_idle_notifier_requests[] = {
	{ "destroy", "", empty_types },
	{ "get_idle_notification", "nuo", seat_types },
};

static const struct wl_interface ext_idle_notifier_v1_interface = {
	"ext_idle_notifier_v1",
	2,
	2,
	ext_idle_notifier_requests,
	0,
	NULL
};

static const struct wl_message ext_idle_notification_requests[] = {
	{ "destroy", "", empty_types },
};

static const struct wl_message ext_idle_notification_events[] = {
	{ "idled", "", empty_types },
	{ "resumed", "", empty_types },
};

static const struct wl_interface ext_idle_notification_v1_interface = {
	"ext_idle_notification_v1",
	2,
	1,
	ext_idle_notification_requests,
	2,
	ext_idle_notification_events
};

#define IDLE_TIMEOUT_MS 1000

static uint32_t notifier_global_name = 0;
static uint32_t notifier_global_version = 1;
static uint32_t seat_global_name = 0;
static uint32_t seat_global_version = 1;

static long long now_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_REALTIME, &ts);
	return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static void on_idled(void *data, struct ext_idle_notification_v1 *n)
{
	(void)data; (void)n;
	printf("IDLE %lld\n", now_ms() - IDLE_TIMEOUT_MS);
	fflush(stdout);
}

static void on_resumed(void *data, struct ext_idle_notification_v1 *n)
{
	(void)data; (void)n;
	printf("ACTIVE\n");
	fflush(stdout);
}

static const struct ext_idle_notification_v1_listener idle_listener = {
	on_idled,
	on_resumed
};

static void registry_global(void *data, struct wl_registry *registry,
			    uint32_t name, const char *interface, uint32_t version)
{
	(void)data; (void)registry;
	if (strcmp(interface, "ext_idle_notifier_v1") == 0) {
		notifier_global_name = name;
		notifier_global_version = version;
	} else if (strcmp(interface, "wl_seat") == 0) {
		seat_global_name = name;
		seat_global_version = version;
	}
}

static void registry_global_remove(void *data, struct wl_registry *registry,
				   uint32_t name)
{
	(void)data; (void)registry; (void)name;
}

static const struct wl_registry_listener registry_listener = {
	registry_global,
	registry_global_remove
};

int main(void)
{
	struct wl_display *display;
	struct wl_registry *registry;
	struct wl_proxy *seat;
	struct wl_proxy *notifier;
	struct wl_proxy *notification;

	display = wl_display_connect(NULL);
	if (!display) {
		fprintf(stderr, "wl_display_connect failed\n");
		return 1;
	}

	registry = wl_display_get_registry(display);
	wl_registry_add_listener(registry, &registry_listener, NULL);
	if (wl_display_roundtrip(display) < 0) {
		fprintf(stderr, "roundtrip failed\n");
		return 1;
	}

	if (!notifier_global_name || !seat_global_name) {
		fprintf(stderr, "ext_idle_notifier_v1 or wl_seat not available\n");
		return 1;
	}

	seat = wl_registry_bind(registry, seat_global_name,
				&wl_seat_interface, seat_global_version);
	if (!seat) {
		fprintf(stderr, "wl_seat bind failed\n");
		return 1;
	}

	notifier = wl_registry_bind(registry, notifier_global_name,
				    &ext_idle_notifier_v1_interface,
				    notifier_global_version > 2 ? 2 : notifier_global_version);
	if (!notifier) {
		fprintf(stderr, "ext_idle_notifier_v1 bind failed\n");
		return 1;
	}

	notification = wl_proxy_marshal_constructor(notifier, 1,
		&ext_idle_notification_v1_interface,
		NULL, IDLE_TIMEOUT_MS, seat);
	if (!notification) {
		fprintf(stderr, "get_idle_notification failed\n");
		return 1;
	}

	wl_proxy_add_listener(notification,
			      (void (**)(void))&idle_listener, NULL);

	if (wl_display_roundtrip(display) < 0) {
		fprintf(stderr, "initial roundtrip failed\n");
		return 1;
	}

	/* Block forever dispatching events */
	while (wl_display_dispatch(display) >= 0) {
	}

	return 0;
}
