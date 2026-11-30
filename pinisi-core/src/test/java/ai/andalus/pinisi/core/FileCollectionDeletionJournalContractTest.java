package ai.andalus.pinisi.core;
import ai.andalus.pinisi.spi.CollectionDeletionJournal;
import ai.andalus.pinisi.testkit.CollectionDeletionJournalContract;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
class FileCollectionDeletionJournalContractTest extends CollectionDeletionJournalContract {
 @TempDir Path temp;
 @Override protected CollectionDeletionJournal createJournal(){return new FileCollectionDeletionJournal(temp);}
}