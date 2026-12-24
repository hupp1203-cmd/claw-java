package com.claw.cli;

import com.claw.core.model.Message;
import com.claw.tools.builtin.WorkspaceTool;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** A user-selected image only. Model file reads cannot attach arbitrary binary data. */
final class Attachment {
    private static final int LIMIT = 3 * 1024 * 1024;

    static Message load(Path directory, String name, String prompt) throws IOException {
        var file = WorkspaceTool.resolve(directory,name);
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Expected a regular image file");
        byte[] bytes;
        try (var in = Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readNBytes(LIMIT + 1);
        }
        if (bytes.length > LIMIT) throw new IllegalArgumentException("Image exceeds 3 MiB");
        String type;
        if (matches(bytes,0,"89504e470d0a1a0a")) type = "image/png";
        else if (matches(bytes,0,"ffd8ff")) type = "image/jpeg";
        else if (matches(bytes,0,"474946383761") || matches(bytes,0,"474946383961")) type = "image/gif";
        else if (matches(bytes,0,"52494646") && matches(bytes,8,"57454250")) type = "image/webp";
        else throw new IllegalArgumentException("Expected PNG, JPEG, GIF or WebP");
        var source = new Message.ImageBlock.ImageSource(type,Base64.getEncoder().encodeToString(bytes));
        return new Message(Message.Role.USER,List.of(new Message.TextBlock(prompt),new Message.ImageBlock(source)));
    }

    private static boolean matches(byte[] bytes, int offset, String hex) {
        byte[] signature = HexFormat.of().parseHex(hex);
        return bytes.length >= offset + signature.length
                && Arrays.equals(bytes,offset,offset+signature.length,signature,0,signature.length);
    }
}
