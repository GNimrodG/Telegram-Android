package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.HashSet;

/**
 * The picture that a message's notification shows: its photo, sticker or GIF. Downloads what is missing, and converts
 * what the system cannot play. Belongs to one account and is used only on the notifications queue.
 */
final class NotificationImages {

    static final class Image {
        final File file;
        final String mimeType;

        private Image(File file, String mimeType) {
            this.file = file;
            this.mimeType = mimeType;
        }
    }

    private static final String WEBP = "image/webp";
    /** Its own, because a conversion takes a while. */
    private static final DispatchQueue CONVERSIONS = new DispatchQueue("notificationImages");

    private final int currentAccount;
    private final Runnable onConverted;
    /** Files asked for, by name. Each is asked for once, so a download that keeps failing cannot repeat itself. */
    private final HashSet<String> requested = new HashSet<>();
    /** The same for conversions. */
    private final HashSet<String> converted = new HashSet<>();

    /** @param onConverted called when a picture that was missing is ready, on any thread */
    NotificationImages(int account, Runnable onConverted) {
        currentAccount = account;
        this.onConverted = onConverted;
    }

    /** Whether the message has a picture for its notification. A push has none: it only says what kind of message it is. */
    static boolean hasImage(MessageObject message) {
        if (message.isFcmMessage() || message.isSecretMedia() || message.isHiddenSensitive() || DialogObject.isEncryptedDialog(message.getDialogId())) {
            return false;
        }
        TLRPC.Document document = getDocument(message);
        return message.type == MessageObject.TYPE_PHOTO || isSticker(document) || MessageObject.isGifDocument(document);
    }

    /**
     * Returns the message's picture, or null when it has none or it is not ready yet.
     *
     * @param mayDownload whether to start downloading a missing one; the automatic download settings decide too
     */
    Image get(MessageObject message, boolean mayDownload) {
        if (!hasImage(message)) {
            return null;
        }
        TLRPC.Document document = getDocument(message);
        return document != null ? getDocumentImage(message, document, mayDownload) : getPhoto(message, mayDownload);
    }

    /** Whether the file that finished downloading is one of the missing pictures. */
    boolean onFileLoaded(String name) {
        return requested.contains(name);
    }

    void clear() {
        requested.clear();
        converted.clear();
    }

    private static TLRPC.Document getDocument(MessageObject message) {
        TLRPC.MessageMedia media = MessageObject.getMedia(message.messageOwner);
        return media instanceof TLRPC.TL_messageMediaDocument ? media.document : null;
    }

    private static boolean isSticker(TLRPC.Document document) {
        return MessageObject.isStickerDocument(document) || MessageObject.isAnimatedStickerDocument(document, true);
    }

    private Image getPhoto(MessageObject message, boolean mayDownload) {
        FileLoader loader = FileLoader.getInstance(currentAccount);
        File file = loader.getPathToMessage(message.messageOwner);
        if (!file.exists()) {
            // The size that automatic downloads fetch. The one above can be a larger one, for HD.
            TLRPC.Photo photo = MessageObject.getMedia(message.messageOwner).photo;
            TLRPC.PhotoSize size = photo == null ? null : FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
            if (size == null) {
                return null;
            }
            file = loader.getPathToAttach(size);
            if (!file.exists()) {
                if (mayRequest(message, mayDownload) && requested.add(FileLoader.getAttachFileName(size))) {
                    loader.loadFile(ImageLocation.getForPhoto(size, photo), message, null, FileLoader.PRIORITY_HIGH, 0);
                }
                return null;
            }
        }
        return new Image(file, "image/jpeg");
    }

    private Image getDocumentImage(MessageObject message, TLRPC.Document document, boolean mayDownload) {
        FileLoader loader = FileLoader.getInstance(currentAccount);
        String name = FileLoader.getAttachFileName(document);
        File animation = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), name + ".notification.webp");
        if (animation.exists()) {
            return new Image(animation, WEBP);
        }
        File file = loader.getPathToAttach(document, true);
        if (!file.exists()) {
            file = loader.getPathToAttach(document, false);
        }
        if (!file.exists()) {
            if (mayRequest(message, mayDownload) && requested.add(name)) {
                // To where the chat looks for it too: stickers in the cache (1), GIFs with the other files (0).
                loader.loadFile(document, message, FileLoader.PRIORITY_HIGH, isSticker(document) ? 1 : 0);
            }
            return null;
        }
        if (WEBP.equals(document.mime_type)) {
            return new Image(file, WEBP);
        }
        // The limit is there for the many unread messages that the app can start with.
        if (mayDownload && converted.add(name)) {
            convert(file, document.mime_type, animation);
        }
        return null;
    }

    private void convert(File source, String mimeType, File animation) {
        CONVERSIONS.postRunnable(() -> {
            if (animation.exists() || NotificationAnimation.convert(source, mimeType, animation, currentAccount)) {
                onConverted.run();
            }
        });
    }

    private boolean mayRequest(MessageObject message, boolean mayDownload) {
        return mayDownload && DownloadController.getInstance(currentAccount).canDownloadMedia(message);
    }
}
