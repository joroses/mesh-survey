/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.app.di

import org.koin.core.annotation.KoinInternalApi
import org.koin.core.definition.indexKey
import org.koin.plugin.module.dsl.koinApplication
import org.meshtastic.core.repository.SignalSurveyRepository
import org.meshtastic.feature.survey.SurveyMapRepository
import kotlin.test.Test
import kotlin.test.assertEquals

class SurveyKoinBindingTest {

    @OptIn(KoinInternalApi::class)
    @Test
    fun `Android Koin graph binds SignalSurveyRepository to SurveyMapRepository`() {
        val app = koinApplication<AndroidKoinApp>()
        try {
            val key = indexKey(SignalSurveyRepository::class, null, app.koin.scopeRegistry.rootScope.scopeQualifier)
            val primaryType = app.koin.instanceRegistry.instances[key]?.beanDefinition?.primaryType
            assertEquals(SurveyMapRepository::class, primaryType)
        } finally {
            app.close()
        }
    }
}
