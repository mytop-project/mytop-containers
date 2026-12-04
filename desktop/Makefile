PREFIX ?= /usr
BINDIR ?= $(PREFIX)/bin
DATADIR ?= $(PREFIX)/share
APPDIR ?= $(DATADIR)/applications

.PHONY: install check
install:
	@case "$(BINDIR)" in /*) ;; *) echo 'BINDIR must be absolute for desktop launchers.' >&2; exit 1;; esac
	@case "$(APPDIR)" in /*) ;; *) echo 'APPDIR must be absolute for application menu entries.' >&2; exit 1;; esac
	install -d "$(DESTDIR)$(BINDIR)" "$(DESTDIR)$(APPDIR)"
	install -m 755 mytop-containers "$(DESTDIR)$(BINDIR)/mytop-containers"
	container_path=$$(printf '%s' "$(BINDIR)/mytop-containers" | sed 's/[&|]/\\&/g'); \
		sed "s|@MYTOP_CONTAINERS_EXEC@|$$container_path|g" mytop-containers.desktop > "$(DESTDIR)$(APPDIR)/mytop-containers.desktop"
	chmod 644 "$(DESTDIR)$(APPDIR)/mytop-containers.desktop"

check:
	@/bin/sh -n mytop-containers || exit 1
