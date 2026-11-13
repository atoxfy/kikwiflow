/*
 * Copyright 2025 Atoxfy and/or licensed to Atoxfy
 * under one or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information regarding copyright
 * ownership. Atoxfy licenses this file to you under the Apache License,
 * Version 2.0; you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.kikwiflow.persistence.mongodb.repository;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoNamespace;
import com.mongodb.ServerAddress;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.TransactionBody;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import io.kikwiflow.model.execution.BranchPullIntention;
import io.kikwiflow.model.execution.enumerated.MatchPolicy;
import io.kikwiflow.persistence.api.data.UnitOfWork;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.Invocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Compatibilidade com Amazon DocumentDB, sem banco real (o módulo não tem Mongo embarcado/Testcontainers): o
 * driver é substituído por mocks e os testes olham exatamente o que o repositório manda para ele.
 * <ul>
 *   <li>o DocumentDB recusa update com aggregation pipeline ({@code List<Bson>} no lugar do documento de
 *       update) com "Wrong type for parameter u" (código 14) — o {@code BranchPullIntention} e o
 *       {@code resolveCorrelationChild(ALL)} têm de usar {@code $pull} + update filtrado;</li>
 *   <li>o DocumentDB não tem índice curinga ({@code $**}) e responde código 303 — a criação de índices tem de
 *       seguir sem ele.</li>
 * </ul>
 */
@DisplayName("MongoKikwiEngineRepository compatível com Amazon DocumentDB")
class MongoKikwiEngineRepositoryDocumentDbCompatTest {

    private static final Set<String> UPDATE_METHODS = Set.of("updateOne", "updateMany", "findOneAndUpdate");

    private final Map<String, MongoCollection<Document>> collections = new HashMap<>();
    private MongoClient mongoClient;
    private ClientSession session;
    private MongoKikwiEngineRepository repository;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mongoClient = mock(MongoClient.class);
        session = mock(ClientSession.class);
        MongoDatabase database = mock(MongoDatabase.class);

        when(mongoClient.startSession()).thenReturn(session);
        when(session.withTransaction(any(TransactionBody.class)))
                .thenAnswer(inv -> ((TransactionBody<?>) inv.getArgument(0)).execute());
        when(mongoClient.getDatabase(anyString())).thenReturn(database);
        when(database.getCollection(anyString())).thenAnswer(inv -> collection(inv.getArgument(0)));

        repository = new MongoKikwiEngineRepository(mongoClient, "kikwi", true);
    }

    @SuppressWarnings("unchecked")
    private MongoCollection<Document> collection(String name) {
        return collections.computeIfAbsent(name, n -> {
            MongoCollection<Document> c = mock(MongoCollection.class);
            when(c.getNamespace()).thenReturn(new MongoNamespace("kikwi", n));
            return c;
        });
    }

    private static BsonDocument render(Bson bson) {
        return bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
    }

    private static UnitOfWork branchPull(String joinTaskId, String branchId) {
        return new UnitOfWork(null, null, null, null, null, null, null, null, null, null, null, null, null,
                List.of(new BranchPullIntention(joinTaskId, branchId)), null);
    }

    /**
     * Guarda contra regressão: nenhum update/findAndModify enviado ao driver pode levar uma lista (pipeline)
     * como documento de update — é exatamente o que o DocumentDB recusa.
     */
    private void assertNoPipelineUpdates() {
        for (MongoCollection<Document> c : collections.values()) {
            for (Invocation invocation : mockingDetails(c).getInvocations()) {
                if (!UPDATE_METHODS.contains(invocation.getMethod().getName())) {
                    continue;
                }
                for (Object arg : invocation.getArguments()) {
                    if (arg instanceof List<?>) {
                        fail("Update com aggregation pipeline enviado ao driver (DocumentDB recusa): " + invocation);
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("Dado um join/coordenadora AWAITING_BRANCHES e um branch que terminou")
    class BranchPull {

        private MongoCollection<Document> executableTasks;

        @BeforeEach
        void setUp() {
            executableTasks = collection("executable_tasks");
        }

        @Test
        @DisplayName("Quando ainda restam branches, Então só faz $pull do branch e não mexe no status")
        void pullsBranchWithoutReleasing() {
            when(executableTasks.findOneAndUpdate(any(ClientSession.class), any(Bson.class), any(Bson.class),
                    any(FindOneAndUpdateOptions.class)))
                    .thenReturn(new Document("_id", "join-1").append("status", "AWAITING_BRANCHES")
                            .append("pendingBranchIds", List.of("branch-b")));

            repository.commitWork(branchPull("join-1", "branch-a"));

            ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
            ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
            verify(executableTasks).findOneAndUpdate(any(ClientSession.class), filter.capture(), update.capture(),
                    any(FindOneAndUpdateOptions.class));

            assertEquals(new BsonDocument("_id", new BsonString("join-1")), render(filter.getValue()));
            assertEquals(new BsonDocument("$pull", new BsonDocument("pendingBranchIds", new BsonString("branch-a"))),
                    render(update.getValue()));

            verify(executableTasks, never()).updateOne(any(ClientSession.class), any(Bson.class), any(Bson.class));
            verify(executableTasks, never()).updateOne(any(ClientSession.class), any(Bson.class), anyList());
            assertNoPipelineUpdates();
        }

        @Test
        @DisplayName("Quando era o último branch, Então libera com update filtrado por $size: 0 e status AWAITING_BRANCHES")
        void releasesWithFilteredUpdateOnLastBranch() {
            when(executableTasks.findOneAndUpdate(any(ClientSession.class), any(Bson.class), any(Bson.class),
                    any(FindOneAndUpdateOptions.class)))
                    .thenReturn(new Document("_id", "join-1").append("status", "AWAITING_BRANCHES")
                            .append("pendingBranchIds", List.of()));

            repository.commitWork(branchPull("join-1", "branch-b"));

            ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
            ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
            verify(executableTasks).updateOne(any(ClientSession.class), filter.capture(), update.capture());

            String filterJson = render(filter.getValue()).toJson();
            assertTrue(filterJson.contains("\"_id\": \"join-1\""), filterJson);
            assertTrue(filterJson.contains("\"pendingBranchIds\": {\"$size\": 0}"), filterJson);
            assertTrue(filterJson.contains("\"status\": \"AWAITING_BRANCHES\""), filterJson);
            assertEquals(new BsonDocument("$set", new BsonDocument("status", new BsonString("PENDING"))),
                    render(update.getValue()));

            assertNoPipelineUpdates();
        }

        @Test
        @DisplayName("Quando a coordenadora já não existe, Então registra ORPHANED_CHILD_COMPLETION e não tenta liberar")
        void orphanedChildCompletion() {
            when(executableTasks.findOneAndUpdate(any(ClientSession.class), any(Bson.class), any(Bson.class),
                    any(FindOneAndUpdateOptions.class)))
                    .thenReturn(null);

            repository.commitWork(branchPull("join-gone", "branch-a"));

            verify(executableTasks, never()).updateOne(any(ClientSession.class), any(Bson.class), any(Bson.class));
            verify(collection("outbox_events")).bulkWrite(any(ClientSession.class),
                    argThat(writes -> writes.size() == 1));
            assertNoPipelineUpdates();
        }
    }

    @Nested
    @DisplayName("Dado um EVENT_CATCHER em grupo com política ALL")
    class CorrelationAll {

        private MongoCollection<Document> externalTasks;

        @BeforeEach
        @SuppressWarnings("unchecked")
        void setUp() {
            externalTasks = collection("external_tasks");
            com.mongodb.client.FindIterable<Document> found = mock(com.mongodb.client.FindIterable.class);
            when(found.first()).thenReturn(new Document("_id", "child-1").append("correlationKey", "pedido-42"));
            when(externalTasks.find(any(ClientSession.class), any(Bson.class))).thenReturn(found);
        }

        @Test
        @DisplayName("Quando uma filha correlaciona e ainda restam chaves, Então faz $pull da chave e não está satisfeito")
        void pullsCorrelationKey() {
            when(externalTasks.findOneAndUpdate(any(ClientSession.class), any(Bson.class), any(Bson.class),
                    any(FindOneAndUpdateOptions.class)))
                    .thenReturn(new Document("_id", "parent-1").append("pendingCorrelationKeys", List.of("pedido-43")));

            boolean satisfied = repository.resolveCorrelationChild("child-1", "parent-1", MatchPolicy.ALL);

            assertFalse(satisfied);
            ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
            verify(externalTasks).findOneAndUpdate(any(ClientSession.class), any(Bson.class), update.capture(),
                    any(FindOneAndUpdateOptions.class));
            assertEquals(new BsonDocument("$pull",
                            new BsonDocument("pendingCorrelationKeys", new BsonString("pedido-42"))),
                    render(update.getValue()));
            assertNoPipelineUpdates();
        }

        @Test
        @DisplayName("Quando a última chave sai, Então está satisfeito")
        void satisfiedWhenLastKeyLeaves() {
            when(externalTasks.findOneAndUpdate(any(ClientSession.class), any(Bson.class), any(Bson.class),
                    any(FindOneAndUpdateOptions.class)))
                    .thenReturn(new Document("_id", "parent-1").append("pendingCorrelationKeys", List.of()));

            assertTrue(repository.resolveCorrelationChild("child-1", "parent-1", MatchPolicy.ALL));
            assertNoPipelineUpdates();
        }
    }

    @Nested
    @DisplayName("Dado a criação de índices na inicialização")
    class Indexes {

        private MongoCollection<Document> processInstances;
        private final List<String> createdOnProcessInstances = new ArrayList<>();

        @BeforeEach
        void setUp() {
            processInstances = collection("process_instances");
        }

        private void refuseWildcardWith(int code, String message) {
            when(processInstances.createIndex(any(Bson.class), any(IndexOptions.class))).thenAnswer(inv -> {
                String keys = render(inv.getArgument(0)).toJson();
                if (keys.contains("$**")) {
                    BsonDocument response = new BsonDocument("ok", new BsonInt32(0))
                            .append("code", new BsonInt32(code))
                            .append("errmsg", new BsonString(message));
                    throw new MongoCommandException(response, new ServerAddress());
                }
                String name = ((IndexOptions) inv.getArgument(1)).getName();
                createdOnProcessInstances.add(name);
                return name;
            });
        }

        @Test
        @DisplayName("Quando o banco recusa o índice curinga (DocumentDB, 303), Então segue e cria os demais índices")
        void toleratesUnsupportedWildcardIndex() {
            refuseWildcardWith(303, "Index type not supported : $**");

            assertDoesNotThrow(() -> repository.ensureIndexes());

            // tentou os dois curingas, sem abortar no primeiro
            verify(processInstances, times(2)).createIndex(
                    argThat((Bson keys) -> render(keys).toJson().contains("$**")), any(IndexOptions.class));
            assertTrue(createdOnProcessInstances.contains("tenant_status_started_idx"));
            // e seguiu para as coleções seguintes
            verify(collection("outbox_events")).createIndex(any(Bson.class),
                    argThat((IndexOptions o) -> "relay_status_timestamp_idx".equals(o.getName())));
        }

        @Test
        @DisplayName("Quando a recusa vem só pela mensagem (sem o código 303), Então também tolera")
        void toleratesByMessage() {
            refuseWildcardWith(67, "Index type not supported : $**");

            assertDoesNotThrow(() -> repository.ensureIndexes());
        }

        @Test
        @DisplayName("Quando o erro é outro, Então a inicialização falha como antes")
        void otherErrorsStillPropagate() {
            refuseWildcardWith(13, "not authorized on kikwi to execute command createIndexes");

            MongoCommandException thrown = assertThrows(MongoCommandException.class, () -> repository.ensureIndexes());
            assertEquals(13, thrown.getErrorCode());
        }

        @Test
        @DisplayName("Quando o banco é MongoDB, Então os índices curinga são criados normalmente")
        void createsWildcardIndexesOnMongo() {
            when(processInstances.createIndex(any(Bson.class), any(IndexOptions.class))).thenAnswer(inv -> {
                String name = ((IndexOptions) inv.getArgument(1)).getName();
                createdOnProcessInstances.add(name);
                return name;
            });

            repository.ensureIndexes();

            assertTrue(createdOnProcessInstances.containsAll(List.of("active_nodes_wildcard_idx", "variables_wildcard_idx")));
        }
    }
}
