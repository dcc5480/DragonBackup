#!/usr/bin/env bash
# The filesystems the Linux checks of OS-specific behavior need (docs/release-checklist.md,
# "Linux"), made and mounted as root, for the tests to run as the user:
#
#   sudo bash tools/linux_test_mounts.sh up [USER]   # USER: who runs the tests (default: the one running sudo)
#   sudo bash tools/linux_test_mounts.sh down        # unmounts and removes everything up made
#
# up installs the tools (Debian or Ubuntu: apt; elsewhere install the same ones first:
# dosfstools exfatprogs btrfs-progs xfsprogs samba cifs-utils nfs-kernel-server/nfs-utils sshfs),
# then, under /mnt/dragonbackup-test, each writable by USER:
#   fat32 exfat btrfs xfs ext4   disk images (sparse files in /srv/dragonbackup-test) mounted
#                                through loop devices; FAT32's is 4.4 GB, for the 4 GB file check
#   smb                          a Samba share of /srv/dragonbackup-test/smb-share, mounted back
#                                through 127.0.0.1 (user USER, password in .../smb-password, also
#                                for mounting it from the other machines: //HOST/dragonbackup-test)
#   nfs                          an NFS export of /srv/dragonbackup-test/nfs-share, mounted back
#                                through 127.0.0.1 (exported to this machine only)
#   world-with-mount             a world folder with /srv/dragonbackup-test/bind-source bind-mounted
#                                inside it, as mounted/
# Then, as USER, from the repository:
#   python3 tools/filesystems.py --big --mounted /mnt/dragonbackup-test/{fat32,exfat,btrfs,xfs,ext4,smb,nfs} \
#       --bind /mnt/dragonbackup-test/world-with-mount
# sshfs needs no root: mkdir -p ~/sshfs-test && sshfs localhost:/srv/dragonbackup-test/sshfs-share ~/sshfs-test
# (ssh to localhost with a key), then --mounted ~/sshfs-test; fusermount -u ~/sshfs-test after.
set -euo pipefail

ACTION=${1:-}
TEST_USER=${2:-${SUDO_USER:-}}
BASE=/srv/dragonbackup-test
MNT=/mnt/dragonbackup-test
SHARE=dragonbackup-test
SMB_BLOCK_START="# >>> dragonbackup-test"
SMB_BLOCK_END="# <<< dragonbackup-test"
EXPORTS=/etc/exports.d/dragonbackup-test.exports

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
}

case "$ACTION" in
up)
    if [ -z "$TEST_USER" ] || ! id "$TEST_USER" >/dev/null 2>&1; then
        echo "Name the user who runs the tests: sudo bash $0 up USER" >&2
        exit 1
    fi
    uid=$(id -u "$TEST_USER")
    gid=$(id -g "$TEST_USER")
    if command -v apt-get >/dev/null; then
        DEBIAN_FRONTEND=noninteractive apt-get install -y dosfstools exfatprogs btrfs-progs xfsprogs \
            samba cifs-utils nfs-kernel-server nfs-common sshfs
    fi
    mkdir -p "$BASE" "$MNT"
    unmount_all

    # Disk images: FAT32, exFAT, Btrfs, XFS and ext4.
    for fs in fat32 exfat btrfs xfs ext4; do
        img="$BASE/$fs.img"
        rm -f "$img"
        if [ "$fs" = fat32 ]; then truncate -s 4400M "$img"; else truncate -s 1G "$img"; fi
        case "$fs" in
            fat32) mkfs.vfat -F 32 -n DBTEST "$img" >/dev/null ;;
            exfat) mkfs.exfat -n DBTEST "$img" >/dev/null ;;
            btrfs) mkfs.btrfs -q -f "$img" ;;
            xfs) mkfs.xfs -q -f "$img" ;;
            ext4) mkfs.ext4 -q -F "$img" ;;
        esac
        mkdir -p "$MNT/$fs"
        case "$fs" in
            fat32) mount -o loop,uid="$uid",gid="$gid",umask=022 -t vfat "$img" "$MNT/$fs" ;;
            exfat) mount -o loop,uid="$uid",gid="$gid",umask=022 -t exfat "$img" "$MNT/$fs" ;;
            *) mount -o loop "$img" "$MNT/$fs" && chown "$uid:$gid" "$MNT/$fs" ;;
        esac
    done

    # A world folder with a filesystem mounted inside it.
    mkdir -p "$BASE/bind-source" "$MNT/world-with-mount/mounted" "$MNT/world-with-mount/region"
    echo "a file on the mounted filesystem" > "$BASE/bind-source/inside.txt"
    echo "a file of the world" > "$MNT/world-with-mount/level-notes.txt"
    chown -R "$uid:$gid" "$BASE/bind-source" "$MNT/world-with-mount"
    mount --bind "$BASE/bind-source" "$MNT/world-with-mount/mounted"

    # SMB: a share of a folder, mounted back through 127.0.0.1.
    mkdir -p "$BASE/smb-share" "$MNT/smb"
    chown "$uid:$gid" "$BASE/smb-share"
    if ! grep -qF "$SMB_BLOCK_START" /etc/samba/smb.conf; then
        printf '\n%s\n[%s]\n   path = %s\n   valid users = %s\n   read only = no\n   force user = %s\n%s\n' \
            "$SMB_BLOCK_START" "$SHARE" "$BASE/smb-share" "$TEST_USER" "$TEST_USER" "$SMB_BLOCK_END" >> /etc/samba/smb.conf
    fi
    if [ ! -s "$BASE/smb-password" ]; then
        head -c 18 /dev/urandom | base64 | tr -d '/+=' > "$BASE/smb-password"
    fi
    chown "$uid:$gid" "$BASE/smb-password"
    chmod 600 "$BASE/smb-password"
    password=$(cat "$BASE/smb-password")
    printf '%s\n%s\n' "$password" "$password" | smbpasswd -s -a "$TEST_USER" >/dev/null
    systemctl restart smbd 2>/dev/null || systemctl restart smb
    mount -t cifs "//127.0.0.1/$SHARE" "$MNT/smb" \
        -o username="$TEST_USER",password="$password",uid="$uid",gid="$gid",file_mode=0644,dir_mode=0755

    # NFS: an export of a folder to this machine, mounted back through 127.0.0.1.
    mkdir -p "$BASE/nfs-share" "$MNT/nfs" /etc/exports.d
    chown "$uid:$gid" "$BASE/nfs-share"
    echo "$BASE/nfs-share 127.0.0.1(rw,sync,no_subtree_check,all_squash,anonuid=$uid,anongid=$gid)" > "$EXPORTS"
    systemctl restart nfs-kernel-server 2>/dev/null || systemctl restart nfs-server
    exportfs -ra
    mount -t nfs "127.0.0.1:$BASE/nfs-share" "$MNT/nfs"

    # sshfs needs no root; its folder is ready.
    mkdir -p "$BASE/sshfs-share"
    chown "$uid:$gid" "$BASE/sshfs-share"

    echo "Mounted under $MNT:"
    findmnt -rn -o TARGET,FSTYPE | grep "^$MNT" || true
    ;;
down)
    unmount_all
    rm -f "$EXPORTS"
    exportfs -ra 2>/dev/null || true
    if [ -f /etc/samba/smb.conf ] && grep -qF "$SMB_BLOCK_START" /etc/samba/smb.conf; then
        sed -i "/^$SMB_BLOCK_START\$/,/^$SMB_BLOCK_END\$/d" /etc/samba/smb.conf
        systemctl restart smbd 2>/dev/null || systemctl restart smb || true
    fi
    rm -rf "${MNT:?}" "${BASE:?}"
    echo "Removed $MNT and $BASE (the Samba user's password stays; smbpasswd -x USER removes it)."
    ;;
*)
    echo "Usage: sudo bash $0 up [USER] | down" >&2
    exit 1
    ;;
esac
