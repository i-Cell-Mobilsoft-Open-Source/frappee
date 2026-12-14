/*-
 * #%L
 * Frappee
 * %%
 * Copyright (C) 2024 i-Cell Mobilsoft Zrt.
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * #L%
 */
package hu.icellmobilsoft.frappee.hibernate.batch;

import java.security.InvalidParameterException;
import java.sql.Blob;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.text.MessageFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import jakarta.persistence.EntityManager;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.StatelessSession;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.engine.spi.TypedValue;
import org.hibernate.metamodel.spi.MappingMetamodelImplementor;
import org.hibernate.persister.entity.SingleTableEntityPersister;
import org.hibernate.sql.Delete;
import org.hibernate.sql.Insert;
import org.hibernate.sql.Update;
import org.hibernate.type.BasicType;
import org.hibernate.type.ComponentType;
import org.hibernate.type.ConvertedBasicType;
import org.hibernate.type.CustomType;
import org.hibernate.type.ManyToOneType;
import org.hibernate.type.SqlTypes;
import org.hibernate.type.Type;
import org.hibernate.type.descriptor.converter.spi.BasicValueConverter;

import hu.icellmobilsoft.coffee.se.api.exception.BaseException;
import hu.icellmobilsoft.coffee.se.api.exception.TechnicalException;
import hu.icellmobilsoft.coffee.se.logging.Logger;
import hu.icellmobilsoft.coffee.se.util.string.RandomUtil;
import hu.icellmobilsoft.frappee.hibernate.batch.enums.HibernateBatchFaultType;
import hu.icellmobilsoft.frappee.hibernate.util.HibernateEntityHelper;
import hu.icellmobilsoft.frappee.jpa.batch.IJpaBatchService;
import hu.icellmobilsoft.frappee.jpa.batch.enums.Status;

/**
 * Batch mentessekkel foglalkozo osztaly
 * <p>
 * Barmilyen alap tipusu (pl. {@link String}, {@link Long}, {@link java.util.UUID}) es osszetett ({@code @EmbeddedId}, {@code @IdClass}) azonositoju
 * entitasokat kezel. Automatikus id generalas csak {@link String} azonosito eseten tortenik, egyeb azonositokat insert elott ki kell tolteni. A merge
 * metodusok ({@link #batchMerge(Collection)}, {@link #batchMergeNative(Collection, Class)}) nem tamogatjak az osszetett azonositokat.
 *
 * @author imre.scheffer
 * @author robert.kaplar
 * @author csaba.balogh
 * @since 1.0.0
 */
public class HibernateBatchService implements IJpaBatchService {
    private static final Map<Class<?>, String> INSERT_CACHE = new ConcurrentHashMap<>();
    private static final Map<Class<?>, String> UPDATE_CACHE = new ConcurrentHashMap<>();

    /** Constant <code>BATCH_SIZE=100</code> */
    public static final int BATCH_SIZE = 100;

    private static final Logger LOGGER = Logger.getLogger(HibernateBatchService.class);

    private final EntityManager em;

    private final HibernateEntityHelper hibernateEntityHelper;

    private String sqlPostfix;

    private TimeZone dbTimeZone;

    /**
     * Konstruktor.
     *
     * @param em {@link EntityManager}
     * @param hibernateEntityHelper {@link HibernateEntityHelper}
     */
    public HibernateBatchService(EntityManager em, HibernateEntityHelper hibernateEntityHelper) {
        super();
        this.em = em;
        this.hibernateEntityHelper = hibernateEntityHelper;
    }

    /**
     * input validalas.
     *
     * @param entities
     *            - validalni kivant collection
     * @throws BaseException
     *             exception
     */
    protected void validateInput(Collection<?> entities) throws BaseException {
        if (entities == null) {
            LOGGER.warn("Entities is null, the batch operation will be skipped!");
            throw new InvalidParameterException("entities is null!");
        }
        if (entities.isEmpty()) {
            LOGGER.debug("No entity in list, the batch operation will be skipped!");
        }
    }

    /**
     * Hibernate batch mentes. Ezt akkor erdemes hasznalni, amikor a memoria optimalizalas vegett tul sokat kell menteni, de hibernate-en keresztul.
     * Mentesi sebessegen nem gyorsit, de a memoria igenyeket jocskan lejjebb viszi<br>
     * Osszetett azonositot ({@code @EmbeddedId}, {@code @IdClass}) nem tamogat, mert az id {@code null} erteke alapjan dont az insert es az update
     * kozott. Osszetett id eseten {@link #batchInsertNative(Collection, Class)} es {@link #batchUpdateNative(Collection, Class)} hasznalando.
     *
     * @param <E>
     *            - entitas tipusa
     * @param entities
     *            - merge-olni kivant collection
     * @return merge-elt entitas id-k {@link List}-je
     * @throws BaseException
     *             exception, osszetett id eseten is
     */
    @Override
    public <E> List<String> batchMerge(Collection<E> entities) throws BaseException {
        validateInput(entities);
        if (entities.isEmpty()) {
            return Collections.emptyList();
        }
        checkCompositeIdNotSupported(entities, "batchMerge");

        String entityName = entities.iterator().next().getClass().getSimpleName();
        LOGGER.debug(">> batchMerge: [{0}] list of [{1}] elements", entityName, entities.size());
        StatelessSession statelessSession = null;
        try {
            // ha nincs tranzakció nem szabad hogy autoCommit történjen
            em.joinTransaction();

            Session session = em.unwrap(Session.class);
            SessionFactory sessionFactory = session.getSessionFactory();
            statelessSession = sessionFactory.openStatelessSession();

            LOGGER.debug(">> batchMerge: start");
            List<Object> ids = new ArrayList<>(entities.size());
            for (E entity : entities) {
                // ezt az entitas ki kell szedni az entityManagerbol,
                // kulonben ugy fogja erzekelni hogy az adat mar valtozott masik tranzakcioban
                em.detach(entity);

                Object entityId = getIdObject(entity);
                if (entityId == null) {
                    Object id = statelessSession.insert(entity);
                    ids.add(id);
                } else {
                    statelessSession.update(entity);
                    ids.add(entityId);
                }
            }
            LOGGER.debug(">> batchMerge: end");

            return ids.stream().map(Object::toString).toList();
        } catch (Exception e) {
            String msg = MessageFormat.format("Error in batch merge [{0}]: [{1}]", entityName, e.getLocalizedMessage());
            LOGGER.error(msg, e);
            throw new TechnicalException(HibernateBatchFaultType.ENTITY_SAVE_FAILED, msg, e);
        } finally {
            if (statelessSession != null) {
                statelessSession.close();
            }
            LOGGER.debug("<< batchMerge: [{0}] list of [{1}] elements", entityName, entities.size());
        }
    }

    /**
     * Szetvalogatja a beerkezo entitasokat az szerint hogy az id ki van-e toltve vagy sem es aszerint kuldi be a megfelelo metodusokba.<br>
     * Klasszikus PreparedStatement alapon mukododo batch mentes. A SQL osszeallitasara a hibernate dolgai vannak felhasznalva, de a futas mar
     * klasszikusan folyik. Nagyon gyors a mentes, kicsi memoria hasznalattal<br>
     * Osszetett azonositot ({@code @EmbeddedId}, {@code @IdClass}) nem tamogat, mert az id {@code null} erteke alapjan dont az insert es az update
     * kozott. Osszetett id eseten {@link #batchInsertNative(Collection, Class)} es {@link #batchUpdateNative(Collection, Class)} hasznalando.
     *
     * @param <E>
     *            - entitas tipusa
     * @param entities
     *            - merge-olni kivant collection
     * @param clazz
     *            - a collection-ben levo osztalyok tipusa
     * @return {@link Map}, benne az merge-elt entitas id-k es a hozzajuk tartozo feldolgozas sikeressege
     * @throws BaseException
     *             exception, osszetett id eseten is
     * @see #batchInsertNative(Collection, Class)
     * @see #batchUpdateNative(Collection, Class)
     */
    @Override
    public <E> Map<String, Status> batchMergeNative(Collection<E> entities, Class<E> clazz) throws BaseException {
        validateInput(entities);
        if (entities.isEmpty()) {
            return Collections.emptyMap();
        }
        checkCompositeIdNotSupported(entities, "batchMergeNative");
        Map<Boolean, List<E>> entitiesByIdNullness = entities.stream().collect(Collectors.partitioningBy(e -> getIdObject(e) == null));
        Map<String, Status> mergeResult = new HashMap<>(calculateHashMapCapacity(entities));
        mergeResult.putAll(batchInsertNative(entitiesByIdNullness.get(true), clazz));
        mergeResult.putAll(batchUpdateNative(entitiesByIdNullness.get(false), clazz));
        return mergeResult;
    }

    /**
     * Klasszikus PreparedStatement alapon mukododo batch update mentes. A SQL osszeallitasara a hibernate dolgai vannak felhasznalva, de a futas mar
     * klasszikusan folyik. Nagyon gyors a mentes, kicsi memoria hasznalattal
     *
     * @param <E>
     *            - entitas tipusa
     * @param entities
     *            - update-elni kivant collection
     * @param clazz
     *            - a collection-ben levo osztalyok tipusa
     * @return {@link Map}, benne az update-elt entitas id-k es a hozzajuk tartozo feldolgozas sikeressege
     * @throws BaseException
     *             exception
     */
    @Override
    public <E> Map<String, Status> batchUpdateNative(Collection<E> entities, Class<E> clazz) throws BaseException {
        validateInput(entities);
        if (entities.isEmpty()) {
            return Collections.emptyMap();
        }
        String entityName = entities.iterator().next().getClass().getSimpleName();
        LOGGER.debug(">> batchMerge: [{0}] list of [{1}] elements", entityName, entities.size());

        Map<String, Status> result = new HashMap<>(calculateHashMapCapacity(entities));
        try {
            // ha nincs tranzakció nem szabad hogy autoCommit történjen az executeBatch-ben
            em.joinTransaction();

            Session session = em.unwrap(Session.class);
            SessionFactoryImplementor sfi = (SessionFactoryImplementor) session.getSessionFactory();

            MappingMetamodelImplementor metamodel = sfi.getMappingMetamodel();
            SingleTableEntityPersister persister = (SingleTableEntityPersister) metamodel.getEntityDescriptor(clazz);

            String sql = UPDATE_CACHE.computeIfAbsent(clazz, key -> {
                Update update = new Update(sfi).setTableName(persister.getTableName());
                update.addRestriction(persister.getIdentifierColumnNames());
                update.addRestriction(persister.getVersionColumnName());

                String[] entityFieldNames = getEntityFieldNamesForUpdate(persister);
                for (String name : entityFieldNames) {
                    update.addAssignments(persister.getPropertyColumnNames(name));
                }
                // where column automatan belekerul

                return update.toStatementString() + StringUtils.defaultString(getSqlPostfix());
            });

            dbTimeZone = sfi.getSessionFactoryOptions().getJdbcTimeZone();

            LOGGER.debug("Running update:\n[{0}]", sql);

            session.doWork(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    int i = 1;
                    LOGGER.debug(">> batchMerge: start");

                    // temporalis lista, max {batchSize} elemet tartalmaz
                    List<Object> tmpProcessingEntities = new ArrayList<>(batchSize());

                    for (E entity : entities) {
                        handleUpdateAudit(entity);

                        // klasszikus parameter betoltesek: ps.setLong(1, entity.getVersion() + 1);
                        setParametersForUpdate(ps, persister, entity);
                        ps.addBatch();

                        // ezt az entitast ki kell szedni az entityManagerbol,
                        // kulonben ugy fogja erzekelni hogy az adat mar valtozott masik tranzakcioban
                        em.detach(entity);

                        // mivel {batchSize} csomagokban hajtjuk vegre a muveletet, meg kell jelolnunk azokat az entitasokat amiken vegigmegyunk
                        tmpProcessingEntities.add(getIdObject(entity));

                        if (i % batchSize() == 0) {
                            executeBatch(result, ps, tmpProcessingEntities);
                            tmpProcessingEntities.clear();
                        }
                        i++;
                    }

                    if (!tmpProcessingEntities.isEmpty()) {
                        executeBatch(result, ps, tmpProcessingEntities);
                    }

                    LOGGER.debug(">> batchMerge: end");
                } catch (SQLException e) {
                    String msg = MessageFormat.format("SQLException in batch merge [{0}]: [{1}]", entityName, e.getLocalizedMessage());
                    LOGGER.error(msg, e);
                    throw new RuntimeException(msg, e);
                }
            });
            return result;
        } catch (Exception e) {
            String msg = MessageFormat.format("Exception in batch merge [{0}]: [{1}]", entityName, e.getLocalizedMessage());
            LOGGER.error(msg, e);
            throw new TechnicalException(HibernateBatchFaultType.ENTITY_SAVE_FAILED, msg, e);
        } finally {
            LOGGER.debug("<< batchMerge: [{0}] list of [{1}] elements", entityName, entities.size());
        }
    }

    /**
     * Visszaadja a módosítható entitás mezők neveit tömbben.
     *
     * @param persister
     *            {@link SingleTableEntityPersister}
     * @return módosítható entitás mezők nevei tömb
     */
    protected String[] getEntityFieldNamesForUpdate(SingleTableEntityPersister persister) {
        String[] allPropertyNames = persister.getPropertyNames();
        boolean[] propertiesToUpdate = persister.getPropertyUpdateability();

        List<String> entityFieldnameList = new ArrayList<>();
        for (int i = 0; i < propertiesToUpdate.length; i++) {
            if (propertiesToUpdate[i]) {
                entityFieldnameList.add(allPropertyNames[i]);
            }
        }

        return entityFieldnameList.stream().toArray(String[]::new);
    }

    /**
     * Klasszikus PreparedStatement alapon mukododo batch insert mentes. A SQL osszeallitasara a hibernate dolgai vannak felhasznalva, de a futas mar
     * klasszikusan folyik. Nagyon gyors a mentes, kicsi memoria hasznalattal
     *
     * @param <E>
     *            - entitas tipusa
     * @param entities
     *            - insertalni kivant collection
     * @param clazz
     *            - a collection-ben levo osztalyok tipusa
     * @return {@link Map}, benne az insertalt entitas id-k es a hozzajuk tartozo feldolgozas sikeressege
     * @throws BaseException
     *             exception
     */
    @Override
    public <E> Map<String, Status> batchInsertNative(Collection<E> entities, Class<E> clazz) throws BaseException {
        validateInput(entities);
        if (entities.isEmpty()) {
            return Collections.emptyMap();
        }
        String entityName = entities.iterator().next().getClass().getSimpleName();
        LOGGER.debug(">> batchInsertNative: [{0}] list of [{1}] elements", entityName, entities.size());

        Map<String, Status> result = new HashMap<>(calculateHashMapCapacity(entities));
        try {
            // ha nincs tranzakció nem szabad hogy autoCommit történjen az executeBatch-ben
            em.joinTransaction();

            Session session = em.unwrap(Session.class);
            SessionFactoryImplementor sfi = (SessionFactoryImplementor) session.getSessionFactory();

            MappingMetamodelImplementor metamodel = sfi.getMappingMetamodel();
            SingleTableEntityPersister persister = (SingleTableEntityPersister) metamodel.getEntityDescriptor(clazz);

            String sql = INSERT_CACHE.computeIfAbsent(clazz, key -> {
                Insert insert = new Insert(sfi).setTableName(persister.getTableName());
                // id oszlopok
                for (String idColumnName : persister.getIdentifierColumnNames()) {
                    insert.addColumn(idColumnName);
                }
                // tobbi oszlop
                String[] entityFieldNames = getEntityFieldNamesForInsert(persister);
                for (String name : entityFieldNames) {
                    insert.addColumns(persister.getPropertyColumnNames(name));
                }

                return insert.toStatementString() + StringUtils.defaultString(getSqlPostfix());
            });

            dbTimeZone = sfi.getSessionFactoryOptions().getJdbcTimeZone();
            LOGGER.debug("Running insert:\n[{0}]", sql);
            session.doWork(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    int i = 1;
                    LOGGER.debug(">> batchInsertNative: start");

                    // temporalis lista, max {batchSize} elemet tartalmaz
                    List<Object> tmpProcessingEntities = new ArrayList<>(batchSize());

                    for (E entity : entities) {
                        handleInsertAudit(entity);

                        // klasszikus parameter betoltesek: ps.setLong(1, entity.getVersion() + 1);
                        setParametersForInsert(ps, persister, entity);
                        ps.addBatch();

                        // mivel {batchSize} csomagokban hajtjuk vegre a muveletet, meg kell jelolnunk azokat az entitasokat amiken vegigmegyunk
                        tmpProcessingEntities.add(getIdObject(entity));

                        if (i % batchSize() == 0) {
                            executeBatch(result, ps, tmpProcessingEntities);
                            tmpProcessingEntities.clear();
                        }
                        i++;
                    }

                    if (!tmpProcessingEntities.isEmpty()) {
                        executeBatch(result, ps, tmpProcessingEntities);
                    }

                    LOGGER.debug(">> batchInsertNative: end");
                } catch (SQLException e) {
                    String msg = MessageFormat.format("SQLException in batch insert [{0}]: [{1}]", entityName, e.getLocalizedMessage());
                    LOGGER.error(msg, e);
                    throw new RuntimeException(msg, e);
                }
            });
            return result;
        } catch (Exception e) {
            String msg = MessageFormat.format("Exception in batch insert [{0}]: [{1}]", entityName, e.getLocalizedMessage());
            LOGGER.error(msg, e);
            throw new TechnicalException(HibernateBatchFaultType.ENTITY_SAVE_FAILED, msg, e);
        } finally {
            LOGGER.debug("<< batchInsertNative: [{0}] list of [{1}] elements", entityName, entities.size());
        }
    }

    /**
     * Visszaadja a beszúrható entitás mezők neveit tömbben.
     *
     * @param persister
     *            {@link SingleTableEntityPersister}
     * @return beszúrható entitás mezők nevei tömb
     */
    protected String[] getEntityFieldNamesForInsert(SingleTableEntityPersister persister) {
        String[] allPropertyNames = persister.getPropertyNames();
        boolean[] propertiesToInsert = persister.getPropertyInsertability();
        List<String> entityFieldnameList = new ArrayList<>();
        for (int i = 0; i < propertiesToInsert.length; i++) {
            if (propertiesToInsert[i]) {
                entityFieldnameList.add(allPropertyNames[i]);
            }
        }

        return entityFieldnameList.stream().toArray(String[]::new);
    }

    /**
     * Klasszikus PreparedStatement alapon mukododo batch delete. A SQL osszeallitasara a hibernate dolgai vannak felhasznalva, de a futas mar
     * klasszikusan folyik. Nagyon gyors a törlés, kicsi memoria hasznalattal
     *
     * @param <E>
     *            - entitas tipusa
     * @param entities
     *            - torolni kivant collection
     * @param clazz
     *            - a collection-ben levo osztalyok tipusa
     * @return {@link Map}, benne az torolt entitas id-k es a hozzajuk tartozo feldolgozas sikeressege
     * @throws BaseException
     *             exception
     */
    @Override
    public <E> Map<String, Status> batchDeleteNative(Collection<E> entities, Class<E> clazz) throws BaseException {
        validateInput(entities);
        if (entities.isEmpty()) {
            return Collections.emptyMap();
        }
        String entityName = entities.iterator().next().getClass().getSimpleName();
        LOGGER.debug(">> batchDeleteNative: [{0}] list of [{1}] elements", entityName, entities.size());

        Map<String, Status> result = new HashMap<>(calculateHashMapCapacity(entities));
        try {
            // ha nincs tranzakció nem szabad hogy autoCommit történjen az executeBatch-ben
            em.joinTransaction();

            Session session = em.unwrap(Session.class);

            SessionFactoryImplementor sfi = (SessionFactoryImplementor) session.getSessionFactory();
            MappingMetamodelImplementor metamodel = sfi.getMappingMetamodel();
            SingleTableEntityPersister persister = (SingleTableEntityPersister) metamodel.getEntityDescriptor(clazz);

            Delete delete = new Delete(sfi);
            delete.setTableName(persister.getTableName());
            delete.addColumnRestriction(persister.getIdentifierColumnNames());

            String sql = delete.toStatementString();
            LOGGER.debug("Running delete:\n[{0}]", sql);
            session.doWork(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    LOGGER.debug(">> batchDeleteNative: start");
                    int i = 1;

                    // temporalis lista, max {batchSize} elemet tartalmaz
                    List<Object> tmpProcessingEntities = new ArrayList<>(batchSize());

                    for (E entity : entities) {
                        setParametersForDelete(ps, persister, entity);
                        ps.addBatch();

                        // mivel {batchSize} csomagokban hajtjuk vegre a muveletet, meg kell jelolnunk azokat az entitasokat amiken vegigmegyunk
                        tmpProcessingEntities.add(getIdObject(entity));

                        if (i % batchSize() == 0) {
                            executeBatch(result, ps, tmpProcessingEntities);
                            tmpProcessingEntities.clear();
                        }
                        i++;
                    }

                    if (!tmpProcessingEntities.isEmpty()) {
                        executeBatch(result, ps, tmpProcessingEntities);
                    }

                    LOGGER.debug(">> batchDeleteNative: end");
                } catch (SQLException e) {
                    String msg = MessageFormat.format("SQLException in batch Delete [{0}]: [{1}]", entityName, e.getLocalizedMessage());
                    LOGGER.error(msg, e);
                    throw new RuntimeException(msg, e);
                }
            });
            return result;
        } catch (Exception e) {
            String msg = MessageFormat.format("Exception in batch delete [{0}]: [{1}]", entityName, e.getLocalizedMessage());
            LOGGER.error(msg, e);
            throw new TechnicalException(HibernateBatchFaultType.ENTITY_DELETE_FAILED, msg, e);
        } finally {
            LOGGER.debug("<< batchDeleteNative: [{0}] list of [{1}] elements", entityName, entities.size());
        }
    }

    /**
     * Parameterek beallitasa az update szamara.
     *
     * @param <E>
     *            - entitas tipusa
     * @param ps
     *            - beallitando preparedStatement
     * @param persister
     *            - persister
     * @param entity
     *            - modositani kivant entitas
     * @throws SQLException
     *             exception
     */
    protected <E> void setParametersForUpdate(PreparedStatement ps, SingleTableEntityPersister persister, E entity)
            throws SQLException {
        int i = 1;

        // Update version
        Object oldVersion = persister.getVersion(entity);
        Object newVersion = persister.getVersionJavaType().next(oldVersion, null, null, null, null);
        persister.setPropertyValue(entity, persister.getVersionPropertyIndex(), newVersion);

        for (int j = 0; j < persister.getPropertyUpdateability().length; j++) {
            if (persister.getPropertyUpdateability()[j]) {
                Object value = persister.getPropertyValue(entity, j);
                Type type = persister.getPropertyTypes()[j];
                setPsObject(ps, i, type, value);
                i++;
            }
        }

        // where
        Object entityId = persister.getIdentifier(entity, (SharedSessionContractImplementor) null);
        for (TypedValue idPart : getIdParts(persister, entityId)) {
            setPsObject(ps, i, idPart.getType(), idPart.getValue());
            i++;
        }
        ps.setObject(i, oldVersion);
    }

    /**
     * Parameterek beallitasa az insert szamara.
     *
     * @param <E>
     *            - entitas tipusa
     * @param ps
     *            - beallitando preparedStatement
     * @param persister
     *            - persister
     * @param entity
     *            - beszurni kivant entitas
     * @throws SQLException
     *             exception
     */
    protected <E> void setParametersForInsert(PreparedStatement ps, SingleTableEntityPersister persister, E entity)
            throws SQLException {
        int i = 1;

        // elso a PK, String id eseten generalunk ha nincs kitoltve
        Type idType = persister.getIdentifierType();
        Object entityId = persister.getIdentifier(entity, (SharedSessionContractImplementor) null);
        if (entityId == null && idType instanceof BasicType<?> basicType && String.class.isAssignableFrom(basicType.getReturnedClass())) {
            entityId = generateId();
            persister.setIdentifier(entity, entityId, (SharedSessionContractImplementor) null);
        }
        validateIdForInsert(persister, entityId);

        for (TypedValue idPart : getIdParts(persister, entityId)) {
            setPsObject(ps, i, idPart.getType(), idPart.getValue());
            i++;
        }

        // Init version
        Object version = persister.getVersionJavaType().seed(null, null, null, null);
        persister.setPropertyValue(entity, persister.getVersionPropertyIndex(), version);

        for (int j = 0; j < persister.getPropertyInsertability().length; j++) {
            if (persister.getPropertyInsertability()[j]) {
                Object value = persister.getPropertyValue(entity, j);
                Type type = persister.getPropertyTypes()[j];
                setPsObject(ps, i, type, value);
                i++;
            }
        }
    }

    /**
     * Parameterek beallitasa a delete szamara.
     *
     * @param <E>
     *            - entitas tipusa
     * @param ps
     *            - beallitando preparedStatement
     * @param persister
     *            - persister
     * @param entity
     *            - torolni kivant entitas
     * @throws SQLException
     *             exception
     */
    protected <E> void setParametersForDelete(PreparedStatement ps, SingleTableEntityPersister persister, E entity) throws SQLException {
        int i = 1;

        Object entityId = persister.getIdentifier(entity, (SharedSessionContractImplementor) null);
        for (TypedValue idPart : getIdParts(persister, entityId)) {
            setPsObject(ps, i, idPart.getType(), idPart.getValue());
            i++;
        }
    }

    /**
     * Id reszek visszaadasa tipussal egyutt, a persister id oszlopainak sorrendjeben. Alap tipusu id eseten egy elemu a lista, osszetett id
     * ({@code @EmbeddedId}, {@code @IdClass}) eseten minden id resz kulon elem.
     *
     * @param persister
     *            - persister
     * @param entityId
     *            - entitas id
     * @return id reszek {@link List}-je
     */
    protected List<TypedValue> getIdParts(SingleTableEntityPersister persister, Object entityId) {
        Type idType = persister.getIdentifierType();
        if (idType instanceof ComponentType componentType) {
            Type[] subtypes = componentType.getSubtypes();
            List<TypedValue> idParts = new ArrayList<>(subtypes.length);
            for (int n = 0; n < subtypes.length; n++) {
                idParts.add(new TypedValue(subtypes[n], componentType.getPropertyValue(entityId, n)));
            }
            return idParts;
        }
        return List.of(new TypedValue(idType, entityId));
    }

    /**
     * Insert elotti ellenorzes, hogy az id (osszetett id eseten minden resze) ki van-e toltve.
     *
     * @param persister
     *            - persister
     * @param entityId
     *            - entitas id
     * @throws IllegalArgumentException
     *             ha az id vagy barmely resze null
     */
    protected void validateIdForInsert(SingleTableEntityPersister persister, Object entityId) {
        if (entityId == null) {
            throw new IllegalArgumentException(
                    MessageFormat.format("Id field [{0}] value cannot be null, only String ids are generated", persister.getIdentifierPropertyName()));
        }
        if (persister.getIdentifierType() instanceof ComponentType componentType) {
            String[] propertyNames = componentType.getPropertyNames();
            List<TypedValue> idParts = getIdParts(persister, entityId);
            for (int n = 0; n < propertyNames.length; n++) {
                if (idParts.get(n).getValue() == null) {
                    throw new IllegalArgumentException(MessageFormat.format("Id field [{0}] value cannot be null", propertyNames[n]));
                }
            }
        }
    }

    /**
     * Adott objektum {@link PreparedStatement}-be valo behelyettesitese.
     *
     * @param <E>
     *            - entitas tipusa
     * @param ps
     *            - beallitando preparedStatement
     * @param parameterIndex
     *            - parameter indexe
     * @param type
     *            - parameter tipusa
     * @param value
     *            - parameter erteke
     * @throws SQLException
     *             exception
     */
    @SuppressWarnings("unchecked")
    protected <E> void setPsObject(PreparedStatement ps, int parameterIndex, Type type, Object value) throws SQLException {
        if (value == null) {
            ps.setNull(parameterIndex, SqlTypes.NULL);
            return;
        }

        if (type instanceof CustomType) {
            setCustomTypePsObject(ps, parameterIndex, (CustomType<?>) type, value);
        } else if (type instanceof ManyToOneType) {
            E manyToOneEntity = (E) value;
            ps.setObject(parameterIndex, hibernateEntityHelper.getLazyId(manyToOneEntity));
        } else if (type instanceof ConvertedBasicType) {
            // konverterrel rendelkező típusok kezelése
            setConvertedBasicTypePsObject(ps, parameterIndex, (ConvertedBasicType<?>) type, value);
        } else if (type instanceof BasicType) {
            setBasicTypePsObject(ps, parameterIndex, (BasicType<?>) type, value);
        } else {
            ps.setObject(parameterIndex, value);
        }
    }

    /**
     * Sets a {@link CustomType} object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param customType
     *            {@link CustomType}.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setCustomTypePsObject(PreparedStatement ps, int parameterIndex, CustomType<?> customType, Object value) throws SQLException {
        // Általunk nem kezelt custom type, így rábízzuk a driver-re, hogy próbálja meg feloldani.
        LOGGER.debug("Unhandled custom type: [{0}]", customType.getName());

        ps.setObject(parameterIndex, value);
    }

    /**
     * Sets a {@link ConvertedBasicType} object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param convertedBasicType
     *            {@link ConvertedBasicType}.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    @SuppressWarnings("unchecked")
    protected void setConvertedBasicTypePsObject(PreparedStatement ps, int parameterIndex, ConvertedBasicType<?> convertedBasicType, Object value)
            throws SQLException {
        BasicValueConverter<Object, Object> valueConverter = (BasicValueConverter<Object, Object>) convertedBasicType.getValueConverter();
        setBasicTypePsObject(ps, parameterIndex, convertedBasicType, valueConverter.toRelationalValue(value));
    }

    /**
     * Sets a {@link BasicType} object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param basicType
     *            {@link BasicType}.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setBasicTypePsObject(PreparedStatement ps, int parameterIndex, BasicType<?> basicType, Object value) throws SQLException {
        switch (basicType.getJdbcType().getJdbcTypeCode()) {
        case SqlTypes.DATE:
            setDatePsObject(ps, parameterIndex, value);
            break;
        case SqlTypes.TIME:
        case SqlTypes.TIME_WITH_TIMEZONE:
            setTimePsObject(ps, parameterIndex, value);
            break;
        case SqlTypes.TIMESTAMP:
        case SqlTypes.TIMESTAMP_UTC:
        case SqlTypes.TIMESTAMP_WITH_TIMEZONE:
            setTimestampPsObject(ps, parameterIndex, value);
            break;
        case SqlTypes.BOOLEAN:
            setBooleanPsObject(ps, parameterIndex, value);
            break;
        case SqlTypes.CHAR:
            ps.setString(parameterIndex, String.valueOf(value));
            break;
        case SqlTypes.BLOB:
        case SqlTypes.VARBINARY:
        case SqlTypes.LONGVARBINARY:
            setBinaryPsObject(ps, parameterIndex, value);
            break;
        case SqlTypes.TINYINT:
            if (value instanceof Enum) {
                Enum<?> v = (Enum<?>) value;
                ps.setInt(parameterIndex, v.ordinal());
            }
            if (value instanceof Byte) {
                ps.setByte(parameterIndex, (Byte) value);
            }
            break;
        case SqlTypes.VARCHAR:
            ps.setString(parameterIndex, String.valueOf(value));
            break;
        default:
            ps.setObject(parameterIndex, value);
        }
    }

    /**
     * Sets a date object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setDatePsObject(PreparedStatement ps, int parameterIndex, Object value) throws SQLException {
        java.sql.Date date = toSQLDate(value);
        if (date == null) {
            // Ilyennek nem lenne szabad előfordulnia, de ha mégis null a konvertált date, akkor a részünkről nem lefedett típussal van dolgunk,
            // ezért ilyenkor rábízzuk a driver-re, hogy próbálja meg feloldani.
            LOGGER.debug("Unhandled date type: [{0}]", value.getClass().getSimpleName());
            ps.setObject(parameterIndex, value);
        } else {
            ps.setDate(parameterIndex, date);
        }
    }

    /**
     * Converts an object to {@link java.sql.Date}.
     *
     * @param value
     *            the object.
     * @return the converted {@link java.sql.Date} or null in case of unhandled java type.
     */
    protected java.sql.Date toSQLDate(Object value) {
        java.sql.Date date = null;

        if (value instanceof java.sql.Date) {
            date = (java.sql.Date) value;
        } else if (value instanceof LocalDate) {
            LocalDate localDate = (LocalDate) value;
            date = java.sql.Date.valueOf(localDate);
        } else if (value instanceof Date) {
            Date utilDate = (Date) value;
            date = new java.sql.Date(utilDate.getTime());
        } else if (value instanceof Calendar) {
            Calendar calendar = (Calendar) value;
            date = new java.sql.Date(calendar.getTimeInMillis());
        }

        return date;
    }

    /**
     * Sets a time object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setTimePsObject(PreparedStatement ps, int parameterIndex, Object value) throws SQLException {
        Time time = toSQLTime(value);
        if (time == null) {
            // Ilyennek nem lenne szabad előfordulnia, de ha mégis null a konvertált time, akkor a részünkről nem lefedett típussal van dolgunk,
            // ezért ilyenkor rábízzuk a driver-re, hogy próbálja meg feloldani.
            LOGGER.debug("Unhandled time type: [{0}]", value.getClass().getSimpleName());
            ps.setObject(parameterIndex, value);
        } else if (dbTimeZone == null) {
            ps.setTime(parameterIndex, time);
        } else {
            ps.setTime(parameterIndex, time, Calendar.getInstance(dbTimeZone));
        }
    }

    /**
     * Converts an object to {@link java.sql.Time}.
     *
     * @param value
     *            the object.
     * @return the converted {@link java.sql.Time} or null in case of unhandled java type.
     */
    protected Time toSQLTime(Object value) {
        Time time = null;

        if (value instanceof Time) {
            time = (Time) value;
        } else if (value instanceof LocalTime) {
            LocalTime localTime = (LocalTime) value;
            time = Time.valueOf(localTime);
        } else if (value instanceof OffsetTime) {
            OffsetTime offsetTime = ((OffsetTime) value).withOffsetSameInstant(getZoneOffset(ZoneId.systemDefault()));
            time = Time.valueOf(offsetTime.toLocalTime());
        } else if (value instanceof Date) {
            Date date = (Date) value;
            time = new Time(date.getTime());
        } else if (value instanceof Calendar) {
            Calendar calendar = (Calendar) value;
            time = new Time(calendar.getTimeInMillis());
        }

        return time;
    }

    /**
     * Sets a timestamp object in the prepared statement.<br>
     * Be careful to use {@link Instant}, not every prepared statement implementation has converter for it.<br>
     * For example oracle prepared statement throws java.sql.Exception, because there is no converter for java.time.Instant to oracle.sql.TIMESTAMP.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setTimestampPsObject(PreparedStatement ps, int parameterIndex, Object value) throws SQLException {
        Timestamp timestamp = toSQLTimestamp(value);
        // Ilyennek nem lenne szabad előfordulnia, de ha mégis null a konvertált timestamp, akkor a részünkről nem lefedett típussal van dolgunk,
        // ezért ilyenkor rábízzuk a driver-re, hogy próbálja meg feloldani.
        if (timestamp == null) {
            LOGGER.debug("Unhandled timestamp type: [{0}]", value.getClass().getSimpleName());
            ps.setObject(parameterIndex, value);
        } else if (dbTimeZone == null) {
            ps.setTimestamp(parameterIndex, timestamp);
        } else {
            ps.setTimestamp(parameterIndex, timestamp, Calendar.getInstance(dbTimeZone));
        }
    }

    /**
     * Converts an object to {@link java.sql.Timestamp}.
     *
     * @param value
     *            the object.
     * @return the converted {@link java.sql.Timestamp} or null in case of unhandled java type.
     */
    protected Timestamp toSQLTimestamp(Object value) {
        Timestamp timestamp = null;

        if (value instanceof Timestamp) {
            timestamp = (Timestamp) value;
        } else if (value instanceof LocalDateTime) {
            LocalDateTime localDateTime = (LocalDateTime) value;
            timestamp = Timestamp.valueOf(localDateTime);
        } else if (value instanceof OffsetDateTime) {
            LocalDateTime localDateTime = ((OffsetDateTime) value).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            timestamp = Timestamp.valueOf(localDateTime);
        } else if (value instanceof ZonedDateTime) {
            LocalDateTime localDateTime = ((ZonedDateTime) value).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            timestamp = Timestamp.valueOf(localDateTime);
        } else if (value instanceof Instant) {
            LocalDateTime localDateTime = ((Instant) value).atZone(ZoneId.systemDefault()).toLocalDateTime();
            timestamp = Timestamp.valueOf(localDateTime);
        } else if (value instanceof Date) {
            Date date = (Date) value;
            timestamp = new Timestamp(date.getTime());
        } else if (value instanceof Calendar) {
            Calendar calendar = (Calendar) value;
            timestamp = new Timestamp(calendar.getTimeInMillis());
        }

        return timestamp;
    }

    /**
     * Sets a boolean object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setBooleanPsObject(PreparedStatement ps, int parameterIndex, Object value) throws SQLException {
        if (value instanceof Boolean) {
            ps.setBoolean(parameterIndex, (Boolean) value);
        } else {
            // Ilyen esetben rábízzuk a driver-re a mappelést
            ps.setObject(parameterIndex, value);
        }
    }

    /**
     * Sets a binary object in the prepared statement.
     *
     * @param ps
     *            the prepared statement.
     * @param parameterIndex
     *            index of the parameter in the prepared statement.
     * @param value
     *            value of the parameter.
     * @throws SQLException
     *             in case of any exception occurs during the process.
     */
    protected void setBinaryPsObject(PreparedStatement ps, int parameterIndex, Object value) throws SQLException {
        if (value instanceof Blob) {
            ps.setBinaryStream(parameterIndex, ((Blob) value).getBinaryStream());
        } else if (value instanceof byte[]) {
            ps.setBytes(parameterIndex, (byte[]) value);
        } else if (value instanceof Byte[]) {
            ps.setBytes(parameterIndex, ArrayUtils.toPrimitive((Byte[]) value));
        } else {
            ps.setObject(parameterIndex, value);
        }
    }

    /**
     * Audit bejegyzes beszurasanak kezelese
     *
     * @param <E>
     *            - entitas tipusa
     * @param entity
     *            - entitas
     */
    protected <E> void handleInsertAudit(E entity) {
    }

    /**
     * Audit bejegyzes modositasanak kezelese.
     *
     * @param <E>
     *            - entitas tipusa
     * @param entity
     *            - entitas
     */
    protected <E> void handleUpdateAudit(E entity) {
    }

    /**
     * ID generalas
     *
     * @return random id
     */
    protected String generateId() {
        return RandomUtil.generateId();
    }

    /**
     * Batch merete
     *
     * @return batch meret
     */
    protected int batchSize() {
        return BATCH_SIZE;
    }

    /**
     * Parameterkent kapott <code>java.util.Date</code> visszadasa <code>java.sql.Timestamp</code>-kent
     *
     * @param date
     *            - datum
     * @return {@link Timestamp}
     */
    public static Timestamp getTimestamp(Date date) {
        return date == null ? null : new Timestamp(date.getTime());
    }

    /**
     * Getter for the field <code>sqlPostfix</code>.
     *
     * @return SQL postfix
     */
    public String getSqlPostfix() {
        return sqlPostfix;
    }

    /**
     * Setter for the field <code>sqlPostfix</code>.
     *
     * @param sqlPostfix
     *            - postfix
     */
    public void setSqlPostfix(String sqlPostfix) {
        this.sqlPostfix = sqlPostfix;
    }

    /**
     * Entity id visszadasa. Ha az entitas id-je nem String, akkor meghivja a <code>toString()</code> metodust.
     *
     * @param entity entitas
     * @return entity id str
     * @deprecated A batch metodusok mar nem hivjak, igy a felulirasa nem befolyasolja a mukodest. Helyette a {@link #getIdObject(Object)}
     * hasznalando.
     */
    @Deprecated(since = "2.2.0", forRemoval = true)
    protected String getId(Object entity) {
        return Objects.toString(getIdObject(entity), null);
    }

    /**
     * Visszaadja az entitas id objektumat.
     *
     * @param entity entitas
     * @return entity id
     */
    protected Object getIdObject(Object entity) {
        return em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(entity);
    }

    /**
     * Returns the db timezone.
     *
     * @return the db timezone.
     */
    protected TimeZone getDbTimeZone() {
        return dbTimeZone;
    }

    /**
     * Returns the {@link ZoneOffset} by {@link ZoneId}.
     *
     * @param zoneId
     *            the {@link ZoneId}.
     * @return {@link ZoneOffset} by {@link ZoneId}.
     */
    protected ZoneOffset getZoneOffset(ZoneId zoneId) {
        return OffsetDateTime.now(zoneId).getOffset();
    }

    private void executeBatch(Map<String, Status> result, PreparedStatement ps, List<Object> tmpProcessedEntities) throws SQLException {
        int[] executeBatchResult = ps.executeBatch();
        addBatchResult(result, tmpProcessedEntities, executeBatchResult);
    }

    private void addBatchResult(Map<String, Status> result, List<Object> entityIds, int[] batchResult) {
        if (entityIds == null || entityIds.isEmpty()) {
            return;
        } else if (entityIds.size() < batchResult.length) {
            throw new IllegalArgumentException("Each batchResult must have an associated entityId!");
        }

        for (int i = 0; i < entityIds.size(); i++) {
            Status status;
            if (i < batchResult.length) {
                int resultCode = batchResult[i];
                status = getStatus(resultCode);
            } else {
                // kevesebb batchResult jött vissza, mint entityId (pl Oracle hajlamos erre, ha a batch utolsó eleme failel el, és log error reject
                // limittel fut), nem tudjuk mi lett a hiányzó rekorddal, UNKNOWN státuszt jelölünk
                status = Status.UNKNOWN;
            }
            result.put(String.valueOf(entityIds.get(i)), status);
        }
    }

    private Status getStatus(int resultCode) {
        if (resultCode > 0) {
            return Status.SUCCESS.setRowsAffected(resultCode);
        } else {
            switch (resultCode) {
            case 0:
                return Status.SUCCESS_NO_UPDATE;
            case Statement.SUCCESS_NO_INFO:
                return Status.SUCCESS_NO_INFO;
            case Statement.EXECUTE_FAILED:
                return Status.EXECUTE_FAILED;
            default:
                return Status.UNKNOWN;
            }
        }
    }

    private <E> void checkCompositeIdNotSupported(Collection<E> entities, String methodName) throws BaseException {
        Class<?> entityClass = entities.iterator().next().getClass();
        SessionFactoryImplementor sfi = (SessionFactoryImplementor) em.unwrap(Session.class).getSessionFactory();
        Type idType = sfi.getMappingMetamodel().getEntityDescriptor(entityClass).getIdentifierType();
        if (idType instanceof ComponentType) {
            String msg = MessageFormat.format(
                    "Batch method [{0}] does not support composite ids (entity: [{1}]), use batchInsertNative/batchUpdateNative instead!", methodName,
                    entityClass.getSimpleName());
            LOGGER.error(msg);
            throw new TechnicalException(HibernateBatchFaultType.ENTITY_SAVE_FAILED, msg);
        }
    }

    private <E> int calculateHashMapCapacity(Collection<E> entities) {
        return (int) Math.ceil(entities.size() / 0.75);
    }
}
