#!/usr/bin/env bash
# The filesystems the Linux checks of OS-specific behavior need, mounted as root for the tests to run as the user, without installing anything:
#
#   sudo bash tools/linux_test_mounts.sh up [--user USER] [--smb //HOST/SHARE [--smb-user NAME] [--smb-options OPTS]]
#   sudo bash tools/linux_test_mounts.sh down
#
# USER: who runs the tests (default: the one running sudo). Nothing goes into the system's
# packages, services or /etc: tools the machine lacks (mkfs.vfat, mkfs.exfat, mkfs.btrfs,
# mkfs.xfs, unfs3) are downloaded as .deb files (apt-get download, Debian or Ubuntu) and
# unpacked into /srv/dragonbackup-test/tools, and run from there. What stays after down: the
# kernel modules the mounts loaded (vfat, exfat, btrfs, xfs, cifs, nfs) until the next restart.
#
# up mounts, under /mnt/dragonbackup-test, each writable by USER:
#   fat32 exfat btrfs xfs ext4   disk images (sparse files in /srv/dragonbackup-test) through
#                                loop devices; FAT32's is 4.4 GB, for the 4 GB file check
#   nfs                          a folder of /srv/dragonbackup-test served by unfs3 (a user-space
#                                NFS server run from the tools folder, on ports 2050 and 2051 of
#                                127.0.0.1 only) and mounted back through the kernel's NFS client
#   smb                          with --smb: an SMB share that already exists (a NAS, another
#                                computer; //HOST/SHARE/FOLDER mounts a folder of it), mounted
#                                through the kernel's SMB client: as a guest,
#                                or with --smb-user (the password is asked); --smb-options adds mount
#                                options (nobrl: locks kept on this machine); the checks write in
#                                a folder of their own in it and remove it after
#   world-with-mount             a world folder with /srv/dragonbackup-test/bind-source bind-mounted
#                                inside it, as mounted/
# A filesystem whose tool cannot be had is skipped, saying so. Then, as USER, from the repository:
#   python3 tools/filesystems.py --big --mounted /mnt/dragonbackup-test/{fat32,exfat,btrfs,xfs,ext4,nfs,smb} \
#       --bind /mnt/dragonbackup-test/world-with-mount
# (leave out the ones up skipped). sshfs needs no root: mkdir -p ~/sshfs-test &&
# sshfs localhost:/srv/dragonbackup-test/sshfs-share ~/sshfs-test, then --mounted ~/sshfs-test;
# fusermount -u ~/sshfs-test after.
set -euo pipefail

ACTION=${1:-}
shift || true
TEST_USER=${SUDO_USER:-}
SMB_SHARE=
SMB_USER=
SMB_OPTIONS=
while [ $# -gt 0 ]; do
    case "$1" in
        --user) TEST_USER=$2; shift 2 ;;
        --smb) SMB_SHARE=$2; shift 2 ;;
        --smb-user) SMB_USER=$2; shift 2 ;;
        --smb-options) SMB_OPTIONS=$2; shift 2 ;;
        *) echo "Unknown option $1" >&2; exit 1 ;;
    esac
done
BASE=/srv/dragonbackup-test
MNT=/mnt/dragonbackup-test
TOOLS=$BASE/tools
ARCH_LIBS="$TOOLS/lib/$(uname -m)-linux-gnu:$TOOLS/usr/lib/$(uname -m)-linux-gnu"

if [ "$(id -u)" != 0 ]; then
    echo "Run it with sudo." >&2
    exit 1
fi

unmount_all() {
    for m in "$MNT"/world-with-mount/mounted "$MNT"/smb "$MNT"/nfs "$MNT"/fat32 "$MNT"/exfat "$MNT"/btrfs "$MNT"/xfs "$MNT"/ext4; do
        if mountpoint -q "$m" 2>/dev/null; then
            umount "$m" || umount -l "$m"
        fi
    done
    if [ -f "$BASE/unfs3.pid" ]; then
        kill "$(cat "$BASE/unfs3.pid")" 2>/dev/null || true
        rm -f "$BASE/unfs3.pid"
    fi
}

# The path of a tool: the system's, else one unpacked from its package into $TOOLS (empty if neither).
tool() {
    local name=$1 package=$2
    if command -v "$name" >/dev/null 2>&1; then
        command -v "$name"
        return
    fi
    for dir in "$TOOLS/sbin" "$TOOLS/usr/sbin" "$TOOLS/usr/bin"; do
        if [ -x "$dir/$name" ]; then
            echo "$dir/$name"
            return
        fi
    done
    if command -v apt-get >/dev/null 2>&1; then
        mkdir -p "$TOOLS/debs"
        if (cd "$TOOLS/debs" && apt-get download "$package" >"$TOOLS/apt-$package.log" 2>&1); then
            for deb in "$TOOLS/debs/${package}_"*.deb; do
                dpkg -x "$deb" "$TOOLS"
            done
            for dir in "$TOOLS/sbin" "$TOOLS/usr/sbin" "$TOOLS/usr/bin"; do
                if [ -x "$dir/$name" ]; then
                    echo "$dir/$name"
                    return
                fi
            done
        fi
    fi
}

run_tool() {
    LD_LIBRARY_PATH="$ARCH_LIBS${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$@"
}

case "$ACTION" in
up)
    if [ -z "$TEST_USER" ] || ! id "$TEST_USER" >/dev/null 2>&1; then
        echo "Name the user who runs the tests: sudo bash $0 up --user USER" >&2
        exit 1
    fi
    uid=$(id -u "$TEST_USER")
    gid=$(id -g "$TEST_USER")
    mkdir -p "$BASE" "$MNT"
    unmount_all
    skipped=()

    # Disk images: FAT32, exFAT, Btrfs, XFS and ext4.
    for fs in fat32 exfat btrfs xfs ext4; do
        case "$fs" in
            fat32) mkfs=$(tool mkfs.vfat dosfstools) ;;
            exfat) mkfs=$(tool mkfs.exfat exfatprogs); [ -n "$mkfs" ] || mkfs=$(tool mkfs.exfat exfat-utils) ;;
            btrfs) mkfs=$(tool mkfs.btrfs btrfs-progs) ;;
            xfs) mkfs=$(tool mkfs.xfs xfsprogs) ;;
            ext4) mkfs=$(tool mkfs.ext4 e2fsprogs) ;;
        esac
        if [ -z "$mkfs" ]; then
            skipped+=("$fs (no mkfs tool for it, and none could be downloaded)")
            echo "$fs: skipped (no mkfs tool, and apt-get download got none: see $TOOLS/apt-*.log)"
            continue
        fi
        img="$BASE/$fs.img"
        rm -f "$img"
        if [ "$fs" = fat32 ]; then truncate -s 4400M "$img"; else truncate -s 1G "$img"; fi
        made=1
        case "$fs" in
            fat32) run_tool "$mkfs" -F 32 -n DBTEST "$img" >/dev/null || made=0 ;;
            exfat) run_tool "$mkfs" -n DBTEST "$img" >/dev/null || made=0 ;;
            btrfs) run_tool "$mkfs" -q -f "$img" || made=0 ;;
            xfs) run_tool "$mkfs" -q -f "$img" || made=0 ;;
            ext4) run_tool "$mkfs" -q -F "$img" || made=0 ;;
        esac
        mkdir -p "$MNT/$fs"
        if [ "$made" = 1 ]; then
            case "$fs" in
                fat32) mount -o loop,uid="$uid",gid="$gid",umask=022 -t vfat "$img" "$MNT/$fs" || made=0 ;;
                exfat) mount -o loop,uid="$uid",gid="$gid",umask=022 -t exfat "$img" "$MNT/$fs" || made=0 ;;
                *) { mount -o loop "$img" "$MNT/$fs" && chown "$uid:$gid" "$MNT/$fs"; } || made=0 ;;
            esac
        fi
        if [ "$made" = 0 ]; then
            skipped+=("$fs (making or mounting it failed: see above)")
            echo "$fs: skipped (making or mounting it failed)"
            rm -f "$img"
            rmdir "$MNT/$fs" 2>/dev/null || true
        else
            echo "$fs: mounted ($mkfs)"
        fi
    done

    # A world folder with a filesystem mounted inside it.
    mkdir -p "$BASE/bind-source" "$MNT/world-with-mount/mounted" "$MNT/world-with-mount/region"
    echo "a file on the mounted filesystem" > "$BASE/bind-source/inside.txt"
    echo "a file of the world" > "$MNT/world-with-mount/level-notes.txt"
    chown -R "$uid:$gid" "$BASE/bind-source" "$MNT/world-with-mount"
    mount --bind "$BASE/bind-source" "$MNT/world-with-mount/mounted"
    echo "world-with-mount: mounted"

    # NFS: unfs3 from the tools folder, serving one folder to this machine only.
    unfsd=$(tool unfsd unfs3)
    if [ -n "$unfsd" ]; then
        mkdir -p "$BASE/nfs-share" "$MNT/nfs"
        chown "$uid:$gid" "$BASE/nfs-share"
        echo "$BASE/nfs-share 127.0.0.1(rw,no_root_squash)" > "$BASE/nfs-exports"
        if ! run_tool "$unfsd" -e "$BASE/nfs-exports" -n 2050 -m 2051 -l 127.0.0.1 -p -t -i "$BASE/unfs3.pid"; then
            skipped+=("nfs (unfs3 did not start: see above)")
            echo "nfs: skipped (unfs3 did not start)"
            rmdir "$MNT/nfs" 2>/dev/null || true
        else
            sleep 1
            # The kernel's client, told the ports, so neither rpcbind nor mount.nfs is needed.
            if mount -t nfs -o vers=3,proto=tcp,port=2050,mountport=2051,mountproto=tcp,nolock,addr=127.0.0.1 \
                    "127.0.0.1:$BASE/nfs-share" "$MNT/nfs"; then
                echo "nfs: mounted ($unfsd)"
            else
                skipped+=("nfs (mounting it failed: see above)")
                echo "nfs: skipped (mounting it failed)"
                rmdir "$MNT/nfs" 2>/dev/null || true
            fi
        fi
    else
        skipped+=("nfs (unfs3 could not be downloaded)")
        echo "nfs: skipped (unfs3 could not be downloaded: $(tail -1 "$TOOLS/apt-unfs3.log" 2>/dev/null))"
    fi

    # SMB: a share that already exists, through the kernel's client.
    if [ -n "$SMB_SHARE" ]; then
        mkdir -p "$MNT/smb"
        host=${SMB_SHARE#//}
        host=${host%%/*}
        ip=$( (getent ahostsv4 "$host" || true) | awk 'NR == 1 {print $1}')
        if [ -n "$SMB_USER" ]; then
            read -r -s -p "Password of $SMB_USER on $SMB_SHARE: " smb_password
            echo
            creds="username=$SMB_USER,password=$smb_password"
        else
            creds="username=guest,password="
        fi
        if [ -n "$ip" ] && mount -t cifs "$SMB_SHARE" "$MNT/smb" \
                -o "ip=$ip,$creds,uid=$uid,gid=$gid,file_mode=0644,dir_mode=0755${SMB_OPTIONS:+,$SMB_OPTIONS}"; then
            # The checks write in a folder of their own; filesystems.py removes what it makes there.
            mkdir -p "$MNT/smb/dragonbackup-test"
            echo "smb: mounted; use --mounted $MNT/smb/dragonbackup-test (removed by down)"
        else
            skipped+=("smb (could not find $host or mount $SMB_SHARE)")
            rmdir "$MNT/smb" 2>/dev/null || true
        fi
    fi

    # sshfs needs no root; its folder is ready.
    mkdir -p "$BASE/sshfs-share"
    chown "$uid:$gid" "$BASE/sshfs-share"

    echo "Mounted under $MNT:"
    findmnt -rn -o TARGET,FSTYPE | grep "^$MNT" || true
    for s in "${skipped[@]+"${skipped[@]}"}"; do
        echo "Skipped: $s"
    done
    ;;
down)
    if mountpoint -q "$MNT/smb" 2>/dev/null; then
        rmdir "$MNT/smb/dragonbackup-test" 2>/dev/null || rm -rf "${MNT:?}/smb/dragonbackup-test"
    fi
    unmount_all
    # Never into a filesystem still mounted there (the SMB share, should its unmount have failed).
    rm -rf --one-file-system "${MNT:?}" "${BASE:?}"
    echo "Removed $MNT and $BASE."
    ;;
*)
    echo "Usage: sudo bash $0 up [--user USER] [--smb //HOST/SHARE [--smb-user NAME] [--smb-options OPTS]] | down" >&2
    exit 1
    ;;
esac
