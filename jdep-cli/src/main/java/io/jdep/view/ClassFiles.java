package io.jdep.view;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

final class ClassFiles {
    private ClassFiles() {
    }

    static String sourceFileName(InputStream input) throws IOException {
        DataInputStream in = new DataInputStream(input);
        if (in.readInt() != 0xCAFEBABE) {
            return null;
        }
        in.readUnsignedShort();
        in.readUnsignedShort();
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 7, 8, 16, 19, 20 -> in.readUnsignedShort();
                case 15 -> {
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.readInt();
                case 5, 6 -> {
                    in.readLong();
                    i++;
                }
                default -> throw new IOException("未知常量池标签: " + tag);
            }
        }
        in.readUnsignedShort();
        in.readUnsignedShort();
        in.readUnsignedShort();
        int interfaces = in.readUnsignedShort();
        for (int i = 0; i < interfaces; i++) {
            in.readUnsignedShort();
        }
        skipMembers(in);
        skipMembers(in);
        int attributes = in.readUnsignedShort();
        for (int i = 0; i < attributes; i++) {
            int nameIndex = in.readUnsignedShort();
            int length = in.readInt();
            if (length < 0) {
                return null;
            }
            if (nameIndex > 0 && nameIndex < utf8.length && "SourceFile".equals(utf8[nameIndex]) && length >= 2) {
                int sourceIndex = in.readUnsignedShort();
                if (length > 2) {
                    readFully(in, length - 2);
                }
                return sourceIndex > 0 && sourceIndex < utf8.length ? utf8[sourceIndex] : null;
            }
            readFully(in, length);
        }
        return null;
    }

    private static void skipMembers(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) {
            in.readUnsignedShort();
            in.readUnsignedShort();
            in.readUnsignedShort();
            int attributes = in.readUnsignedShort();
            for (int j = 0; j < attributes; j++) {
                in.readUnsignedShort();
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("非法属性长度");
                }
                readFully(in, length);
            }
        }
    }

    private static void readFully(DataInputStream in, int length) throws IOException {
        int remaining = length;
        byte[] buffer = new byte[Math.min(remaining, 8192)];
        while (remaining > 0) {
            int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read < 0) {
                throw new IOException("class 文件被截断");
            }
            remaining -= read;
        }
    }
}
