package ai.andalus.pinisi.testkit;
import ai.andalus.pinisi.spi.*;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
/** Durable-operation and optimistic revision contract for deletion journals. */
public abstract class CollectionDeletionJournalContract {
 protected abstract CollectionDeletionJournal createJournal();
 @Test
    protected void createsOperationsAndListsOnlyIncompleteOnes(){
  var journal=createJournal(); var pending=operation("contract-delete-pending",CollectionDeletionStatus.PENDING); var completed=operation("contract-delete-completed",CollectionDeletionStatus.COMPLETED);
  assertTrue(journal.create(pending)); assertFalse(journal.create(pending)); assertTrue(journal.create(completed));
  assertEquals(pending,journal.find(pending.collectionId()).orElseThrow()); assertEquals(List.of(pending),journal.listIncomplete());
 }
 @Test
    protected void replacesUsingMonotonicCompareAndSetRevision(){
  var journal=createJournal(); var pending=operation("contract-delete-cas",CollectionDeletionStatus.PENDING); assertTrue(journal.create(pending));
  var progress=pending.withProgress(CollectionDeletionStatus.IN_PROGRESS,List.of("vectors"),null,null,pending.updatedAt().plusSeconds(1));
  assertTrue(journal.replace(pending,progress)); assertFalse(journal.replace(pending,progress)); assertEquals(progress,journal.find(pending.collectionId()).orElseThrow());
  var completed=progress.withProgress(CollectionDeletionStatus.COMPLETED,List.of("vectors","lexical"),null,null,progress.updatedAt().plusSeconds(1));
  assertTrue(journal.replace(progress,completed)); assertTrue(journal.listIncomplete().isEmpty());
 }
 private static CollectionDeletionOperation operation(String id,CollectionDeletionStatus status){var now=Instant.parse("2026-01-01T00:00:00Z");return new CollectionDeletionOperation(id,status,List.of(),null,null,null,0,now,now);}
}