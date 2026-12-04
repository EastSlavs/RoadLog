package app.roadlog.tracks;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.msfscc.fileinformation.FileStandardInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.Share;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPReply;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

abstract class RemoteBackup implements Closeable {
    enum Protocol {
        FTP(21), SMB(445);

        final int port;

        Protocol(int port) {
            this.port = port;
        }
    }

    record Profile(Protocol protocol, String host, int port, String user, String password,
                   String share, String folder, String domain) {
        static Profile create(Protocol protocol, String host, String port, String user, String password,
                              String share, String folder, String domain) {
            host = host.trim();
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (!host.matches("[a-zA-Z0-9._:%-]{1,253}")) {
                throw new IllegalArgumentException("服务器地址请填写 IP 或主机名");
            }
            int portNumber;
            try {
                portNumber = port.trim().isEmpty() ? protocol.port : Integer.parseInt(port.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("端口应为 1–65535");
            }
            if (portNumber < 1 || portNumber > 65_535) {
                throw new IllegalArgumentException("端口应为 1–65535");
            }
            user = user.trim();
            share = share.trim();
            domain = domain.trim();
            folder = folder.trim().replace('\\', '/').replaceAll("^/+|/+$", "");
            if (unsafe(user) || unsafe(password) || unsafe(share) || unsafe(folder) || unsafe(domain)) {
                throw new IllegalArgumentException("地址和凭据不能包含控制字符");
            }
            for (String part : folder.split("/")) {
                if (part.equals(".") || part.equals("..")) {
                    throw new IllegalArgumentException("目录请填写共享根目录内的路径");
                }
            }
            if (protocol == Protocol.SMB && (share.isEmpty() || share.contains("/")
                    || share.contains("\\") || share.equals(".") || share.equals(".."))) {
                throw new IllegalArgumentException("请输入单独的 SMB 共享名");
            }
            if (protocol == Protocol.SMB && user.isEmpty()) {
                throw new IllegalArgumentException("请输入 SMB 用户名");
            }
            return new Profile(protocol, host, portNumber, user, password, share, folder, domain);
        }

        private static boolean unsafe(String text) {
            return text.length() > 1_024 || text.codePoints().anyMatch(Character::isISOControl);
        }

        String address() {
            String base = host + ":" + port;
            if (protocol == Protocol.SMB) base += "/" + share;
            return folder.isEmpty() ? base : base + "/" + folder;
        }
    }

    abstract List<String> names() throws IOException;
    abstract void put(String name, File source) throws IOException;
    abstract void get(String name, File destination) throws IOException;

    static RemoteBackup connect(Profile profile) throws IOException {
        return profile.protocol() == Protocol.FTP ? new Ftp(profile) : new Smb(profile);
    }

    List<String> listBackups() throws IOException {
        List<String> result = names();
        result.removeIf(name -> !BackupCodec.isBackupName(name));
        result.sort(Comparator.reverseOrder());
        return result;
    }

    void upload(String name, File source) throws IOException {
        validateName(name);
        put(name, source);
    }

    void download(String name, File destination) throws IOException {
        validateName(name);
        get(name, destination);
    }

    private static void validateName(String name) {
        if (!BackupCodec.isBackupName(name)) throw new IllegalArgumentException("备份文件名无效");
    }

    private static final class Ftp extends RemoteBackup {
        private final FTPClient client = new FTPClient();

        Ftp(Profile profile) throws IOException {
            client.setConnectTimeout(10_000);
            client.setDefaultTimeout(18_000);
            client.setDataTimeout(Duration.ofSeconds(25));
            client.setControlEncoding(StandardCharsets.UTF_8.name());
            client.setUseEPSVwithIPv4(true);
            client.setIpAddressFromPasvResponse(false);
            try {
                client.connect(profile.host(), profile.port());
                if (!FTPReply.isPositiveCompletion(client.getReplyCode())) throw error("无法连接 FTP");
                String user = profile.user().isEmpty() ? "anonymous" : profile.user();
                if (!client.login(user, profile.password())) throw error("FTP 登录失败");
                client.enterLocalPassiveMode();
                if (!client.setFileType(FTP.BINARY_FILE_TYPE)) throw error("无法设置 FTP 传输模式");
                if (!profile.folder().isEmpty() && !client.changeWorkingDirectory("/" + profile.folder())) {
                    throw error("无法进入 FTP 备份目录");
                }
            } catch (IOException | RuntimeException ex) {
                closeQuietly(this);
                throw ex;
            }
        }

        @Override
        List<String> names() throws IOException {
            String[] names = client.listNames();
            List<String> result = new ArrayList<>();
            if (names == null && client.getReplyCode() == 550) return result;
            if (names == null) throw error("无法读取 FTP 目录");
            for (String path : names) {
                result.add(path.substring(path.lastIndexOf('/') + 1));
            }
            return result;
        }

        @Override
        void put(String name, File source) throws IOException {
            String partial = name + ".part";
            boolean saved = false;
            try (InputStream in = new FileInputStream(source)) {
                if (!client.storeFile(partial, in)) throw error("无法写入 FTP 备份");
                if (!client.rename(partial, name)) throw error("无法完成 FTP 备份");
                saved = true;
            } finally {
                if (!saved) {
                    try {
                        client.deleteFile(partial);
                    } catch (IOException ignored) {
                        // A disconnected server can leave a .part file. The restore list ignores it.
                    }
                }
            }
        }

        @Override
        void get(String name, File destination) throws IOException {
            try (InputStream in = client.retrieveFileStream(name);
                 OutputStream out = new FileOutputStream(destination)) {
                if (in == null) throw error("无法下载 FTP 备份");
                BackupCodec.copy(in, out);
            }
            if (!client.completePendingCommand()) throw error("FTP 下载未完成");
        }

        private IOException error(String detail) {
            return new IOException(detail + "（" + client.getReplyCode() + "）");
        }

        @Override
        public void close() throws IOException {
            if (client.isConnected()) client.disconnect();
        }
    }

    private static final class Smb extends RemoteBackup {
        private static final Set<SMB2ShareAccess> SHARING = EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ);
        private static final Set<SMB2CreateOptions> FILE_OPTIONS = EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE);
        private final SMBClient client;
        private final String folder;
        private Connection connection;
        private Session session;
        private DiskShare share;

        Smb(Profile profile) throws IOException {
            client = new SMBClient(SmbConfig.builder()
                    .withTimeout(25, TimeUnit.SECONDS)
                    .withSoTimeout(35, TimeUnit.SECONDS)
                    .withSocketFactory(new TimedSocketFactory())
                    .build());
            folder = profile.folder().replace('/', '\\');
            try {
                connection = client.connect(profile.host(), profile.port());
                char[] password = profile.password().toCharArray();
                try {
                    session = connection.authenticate(new AuthenticationContext(
                            profile.user(), password, profile.domain().isEmpty() ? null : profile.domain()));
                } finally {
                    java.util.Arrays.fill(password, '\0');
                }
                Share connected = session.connectShare(profile.share());
                if (!(connected instanceof DiskShare)) {
                    closeQuietly(connected);
                    throw new IOException("请选择 SMB 文件共享");
                }
                share = (DiskShare) connected;
                if (!folder.isEmpty() && !share.folderExists(folder)) {
                    throw new IOException("SMB 备份目录不存在或不可访问");
                }
            } catch (IOException | RuntimeException ex) {
                close();
                throw ex;
            }
        }

        @Override
        List<String> names() {
            List<String> result = new ArrayList<>();
            for (FileIdBothDirectoryInformation entry : share.list(folder)) {
                if ((FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue() & entry.getFileAttributes()) == 0) {
                    result.add(entry.getFileName());
                }
            }
            return result;
        }

        @Override
        void put(String name, File source) throws IOException {
            String partial = location(name + ".part");
            boolean saved = false;
            boolean created = false;
            try (com.hierynomus.smbj.share.File file = share.openFile(partial,
                    EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), SHARING,
                    SMB2CreateDisposition.FILE_CREATE, FILE_OPTIONS);
                 InputStream in = new FileInputStream(source)) {
                created = true;
                try (OutputStream out = file.getOutputStream()) {
                    BackupCodec.copy(in, out);
                }
                file.rename(location(name), false);
                saved = true;
            } finally {
                if (!saved && created) {
                    try {
                        share.rm(partial);
                    } catch (RuntimeException ignored) {
                        // A disconnected server can leave a .part file. The restore list ignores it.
                    }
                }
            }
        }

        @Override
        void get(String name, File destination) throws IOException {
            try (com.hierynomus.smbj.share.File file = share.openFile(location(name),
                    EnumSet.of(AccessMask.GENERIC_READ),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), SHARING,
                    SMB2CreateDisposition.FILE_OPEN, FILE_OPTIONS);
                 OutputStream out = new FileOutputStream(destination)) {
                long size = file.getFileInformation(FileStandardInformation.class).getEndOfFile();
                BackupCodec.checkFileSize(size);
                byte[] chunk = new byte[65_536];
                long offset = 0;
                while (offset < size) {
                    int count = file.read(chunk, offset, 0, (int) Math.min(size - offset, chunk.length));
                    if (count <= 0) throw new IOException("SMB 下载未完成");
                    out.write(chunk, 0, count);
                    offset += count;
                }
            }
        }

        private String location(String name) {
            return folder.isEmpty() ? name : folder + "\\" + name;
        }

        @Override
        public void close() {
            closeQuietly(share);
            closeQuietly(session);
            closeQuietly(connection);
            closeQuietly(client);
        }
    }

    static String message(Exception ex) {
        if (ex instanceof SMBApiException) {
            return "SMB：" + ((SMBApiException) ex).getStatus().name();
        }
        if (ex instanceof java.net.UnknownHostException) return "找不到服务器，请核对地址";
        if (ex instanceof java.net.SocketTimeoutException || ex instanceof java.net.ConnectException) {
            return "无法连接服务器，请检查网络、服务器地址和端口";
        }
        if (ex instanceof IOException && ex.getMessage() != null && ex.getMessage().codePoints()
                .anyMatch(code -> Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN)) {
            return ex.getMessage();
        }
        return "操作失败，请检查连接、目录权限或备份文件";
    }

    private static void closeQuietly(AutoCloseable connection) {
        if (connection == null) return;
        try {
            connection.close();
        } catch (Exception ignored) {
            // Cleanup should not mask a transfer error.
        }
    }

    private static final class TimedSocketFactory extends SocketFactory {
        @Override
        public Socket createSocket() {
            return new Socket(Proxy.NO_PROXY);
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return open(new InetSocketAddress(host, port), null);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return open(new InetSocketAddress(host, port), new InetSocketAddress(localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return open(new InetSocketAddress(host, port), null);
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress localHost, int localPort) throws IOException {
            return open(new InetSocketAddress(host, port), new InetSocketAddress(localHost, localPort));
        }

        private Socket open(InetSocketAddress remote, InetSocketAddress local) throws IOException {
            Socket socket = createSocket();
            try {
                if (local != null) socket.bind(local);
                socket.connect(remote, 10_000);
                return socket;
            } catch (IOException | RuntimeException ex) {
                closeQuietly(socket);
                throw ex;
            }
        }
    }
}
