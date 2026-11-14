package io.local.glassdesk;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;

/**
 * 增强模式的第三个来源：GlassDesk 自己当 adb 客户端，连手机本机的无线调试端口（127.0.0.1:5555）跑命令。
 *
 * 为什么不用常驻助手：一加 13 的 USB 口一切换（拔线、插眼镜、拔眼镜），adb 服务就重启，并清掉它启动过的所有进程，
 * 自建助手和 Shizuku 服务都会没——偏偏拔眼镜那一刻最需要它修窗口。但 adb 服务重启后，
 * 「adb tcpip 5555」打开的端口会自己重新开起来，所以需要时连上去、跑完就断，最稳。
 *
 * 协议是 adb 的老式明文协议（adb tcpip 用的那种）：CNXN → AUTH（RSA 签名 / 公钥）→ OPEN "shell:..." → WRTE/OKAY → CLSE。
 * 第一次用公钥连接时，手机弹「允许 USB 调试吗？」，勾「始终允许」后就记住这把钥匙。
 * 钥匙是 GlassDesk 自己生成的 RSA-2048，存在私有目录（别的 App 读不到）。
 * 手机重启后 5555 端口会关，要从 Mac 再 adb tcpip 5555 一次。
 */
final class AdbClient {
    static final String TAG = "GlassDesk.Adb";
    private static final int A_CNXN = 0x4e584e43, A_AUTH = 0x48545541, A_OPEN = 0x4e45504f,
            A_OKAY = 0x59414b4f, A_CLSE = 0x45534c43, A_WRTE = 0x45545257;
    private static final int AUTH_TOKEN = 1, AUTH_SIGNATURE = 2, AUTH_RSAPUBLICKEY = 3;
    private static final int VERSION = 0x01000000, MAX_DATA = 256 * 1024;
    /** PKCS#1 v1.5 的 SHA-1 DigestInfo 前缀：adbd 把 20 字节的 token 当成 SHA-1 摘要来验签 */
    private static final byte[] SHA1_PREFIX = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
            0x1a, 0x05, 0x00, 0x04, 0x14};

    private static KeyPair keys;

    private AdbClient() {}

    /** 读或生成 GlassDesk 的 adb 钥匙 */
    static synchronized KeyPair keys(Context c) throws Exception {
        if (keys != null) return keys;
        File pub = new File(c.getFilesDir(), "adbkey.pub.der"), priv = new File(c.getFilesDir(), "adbkey.der");
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (pub.exists() && priv.exists()) {
            keys = new KeyPair(kf.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pub.toPath()))),
                    kf.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(priv.toPath()))));
        } else {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            keys = g.generateKeyPair();
            Files.write(pub.toPath(), keys.getPublic().getEncoded());
            Files.write(priv.toPath(), keys.getPrivate().getEncoded());
        }
        return keys;
    }

    /** 端口开着吗（不做认证，300ms 超时） */
    static boolean portOpen() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", 5555), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 跑一条 shell 命令，返回输出；连不上/没授权返回 null。不要在主线程调用。
     * @param authWaitMs 第一次连、手机弹「允许 USB 调试」时等你点的时间
     */
    static String run(Context c, String cmd, int authWaitMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", 5555), 1000);
            s.setSoTimeout(Math.max(5000, authWaitMs));
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            DataInputStream din = new DataInputStream(in);
            KeyPair kp = keys(c);

            send(out, A_CNXN, VERSION, MAX_DATA, "host::glassdesk\0".getBytes(StandardCharsets.UTF_8));
            boolean sentSig = false, sentKey = false;
            while (true) {
                Msg m = read(din);
                if (m.cmd == A_CNXN) break;
                if (m.cmd != A_AUTH || m.arg0 != AUTH_TOKEN) throw new IOException("unexpected " + Integer.toHexString(m.cmd));
                if (!sentSig) {
                    send(out, A_AUTH, AUTH_SIGNATURE, 0, sign(kp.getPrivate(), m.data));
                    sentSig = true;
                } else if (!sentKey) {
                    Log.i(TAG, "adb 钥匙还没被信任，手机上应该弹「允许 USB 调试吗？」");
                    send(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyBlob((RSAPublicKey) kp.getPublic()));
                    sentKey = true;
                } else {
                    throw new IOException("auth rejected");
                }
            }
            s.setSoTimeout(15000);
            int local = 1;
            send(out, A_OPEN, local, 0, ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            while (true) {
                Msg m = read(din);
                if (m.cmd == A_OKAY) continue;
                if (m.cmd == A_WRTE) {
                    result.write(m.data);
                    send(out, A_OKAY, local, m.arg0, new byte[0]);
                } else if (m.cmd == A_CLSE) {
                    send(out, A_CLSE, local, m.arg0, new byte[0]);
                    break;
                }
            }
            return result.toString("UTF-8");
        } catch (Exception e) {
            Log.w(TAG, "adb run failed: " + cmd + " " + e);
            return null;
        }
    }

    // ---------------- 协议细节 ----------------

    private static final class Msg { int cmd, arg0, arg1; byte[] data; }

    private static void send(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        int sum = 0;
        for (byte x : data) sum += x & 0xff;
        b.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~cmd).put(data);
        out.write(b.array());
        out.flush();
    }

    private static Msg read(DataInputStream in) throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = b.getInt();
        m.arg0 = b.getInt();
        m.arg1 = b.getInt();
        int len = b.getInt();
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    private static byte[] sign(PrivateKey key, byte[] token) throws Exception {
        Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        c.init(Cipher.ENCRYPT_MODE, key);
        byte[] in = new byte[SHA1_PREFIX.length + token.length];
        System.arraycopy(SHA1_PREFIX, 0, in, 0, SHA1_PREFIX.length);
        System.arraycopy(token, 0, in, SHA1_PREFIX.length, token.length);
        return c.doFinal(in);
    }

    /** adbd 认的公钥格式：mincrypt 的 RSAPublicKey 结构（小端）再 base64，后面跟一个名字 */
    private static byte[] publicKeyBlob(RSAPublicKey pub) {
        final int words = 2048 / 32;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n = pub.getModulus();
        BigInteger rr = BigInteger.ONE.shiftLeft(2048).modPow(BigInteger.valueOf(2), n);
        BigInteger n0inv = n.remainder(r32).modInverse(r32).negate().mod(r32);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + words * 4 + words * 4 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        BigInteger t = n;
        for (int i = 0; i < words; i++) { b.putInt(t.remainder(r32).intValue()); t = t.shiftRight(32); }
        t = rr;
        for (int i = 0; i < words; i++) { b.putInt(t.remainder(r32).intValue()); t = t.shiftRight(32); }
        b.putInt(pub.getPublicExponent().intValue());
        String s = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " glassdesk@phone\0";
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
