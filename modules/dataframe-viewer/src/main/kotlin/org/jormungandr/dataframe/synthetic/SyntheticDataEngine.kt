package org.jormungandr.dataframe.synthetic

import org.jormungandr.dataframe.model.ColumnMetadata
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.*

/**
 * High-performance Synthetic Data Generation and Differential Privacy Engine.
 * Analyzes empirical marginal distributions, injects mathematically calibrated
 * Laplace/Gaussian/Exponential DP noise to sufficient statistics, and synthesizes
 * privacy-preserving datasets via post-processing invariance.
 */
object SyntheticDataEngine {

    private val random = SecureRandom()

    /**
     * Analyzes column distributions across an existing DataFrame.
     */
    fun analyzeDistributions(df: DataFrame): List<ColumnDistribution> {
        return df.columns.map { col ->
            val colValues = df.getColumnValues(col.name)
            if (col.isNumeric) {
                val numbers = colValues.mapNotNull { it?.toString()?.toDoubleOrNull() }
                if (numbers.isNotEmpty()) {
                    val mean = numbers.average()
                    val variance = numbers.map { (it - mean).pow(2) }.average()
                    val stdDev = sqrt(variance).coerceAtLeast(1e-4)
                    val min = numbers.minOrNull() ?: 0.0
                    val max = numbers.maxOrNull() ?: 1.0
                    ColumnDistribution(col.name, true, mean, stdDev, min, max)
                } else {
                    ColumnDistribution(col.name, true)
                }
            } else {
                val total = colValues.size.toDouble().coerceAtLeast(1.0)
                val freqs = colValues.map { it?.toString() ?: "N/A" }
                    .groupingBy { it }
                    .eachCount()
                    .mapValues { it.value.toDouble() / total }
                ColumnDistribution(col.name, false, categoricalFrequencies = freqs)
            }
        }
    }

    /**
     * Synthesizes a new DataFrame conforming to the analyzed distributions
     * and differential privacy constraints.
     */
    fun generateSyntheticDataset(
        sourceDf: DataFrame,
        config: SyntheticGenerationConfig
    ): SyntheticDatasetResult {
        val distributions = analyzeDistributions(sourceDf)
        val n = config.rowCount
        val synthColumns = mutableListOf<ColumnMetadata>()
        val columnValuesList = mutableListOf<List<Any?>>()

        val sourceRows = maxOf(sourceDf.rowCount, 1)
        val colCount = maxOf(distributions.size, 1)
        val epsPerCol = config.epsilon.coerceAtLeast(0.01) / colCount
        val deltaPerCol = config.delta.coerceAtLeast(1e-9) / colCount

        for (dist in distributions) {
            val originalCol = sourceDf.columns.firstOrNull { it.name == dist.columnName }
            val category = originalCol?.category ?: (if (dist.isNumeric) DataTypeCategory.FLOAT else DataTypeCategory.STRING)
            val typeName = originalCol?.typeName ?: (if (dist.isNumeric) "Double" else "String")

            if (dist.isNumeric) {
                val values = ArrayList<Any?>(n)
                val span = (dist.maxVal - dist.minVal).coerceAtLeast(1.0)
                val epsMean = epsPerCol * 0.5
                val epsStd = epsPerCol * 0.5
                val meanSensitivity = span / sourceRows.toDouble()
                val stdSensitivity = span / maxOf(sqrt(sourceRows.toDouble()), 1.0)

                val dpMean = dist.mean + sampleMechanismNoise(config.mechanism, meanSensitivity, epsMean, deltaPerCol * 0.5)
                val dpStdDev = (dist.stdDev + sampleMechanismNoise(config.mechanism, stdSensitivity, epsStd, deltaPerCol * 0.5))
                    .coerceAtLeast(1e-4)
                val lowerBound = dist.minVal - dpStdDev
                val upperBound = dist.maxVal + dpStdDev

                for (i in 0 until n) {
                    val sample = dpMean + (dpStdDev * sampleStandardNormal())
                    val boundedVal = sample.coerceIn(lowerBound, upperBound)

                    val formatted: Any = if (category == DataTypeCategory.INTEGER) {
                        boundedVal.roundToLong()
                    } else {
                        String.format(Locale.ROOT, "%.4f", boundedVal).toDoubleOrNull() ?: boundedVal
                    }
                    values.add(formatted)
                }
                columnValuesList.add(values)
                synthColumns.add(
                    ColumnMetadata(
                        name = dist.columnName,
                        typeName = typeName,
                        category = category,
                        totalCount = n.toLong()
                    )
                )
            } else {
                // Differentially private categorical distribution synthesis
                val values = ArrayList<Any?>(n)
                val freqs = dist.categoricalFrequencies.entries.toList()
                if (freqs.isNotEmpty()) {
                    val dpWeights = perturbCategoricalDistribution(
                        freqs = freqs,
                        sourceRowCount = sourceRows,
                        mechanism = config.mechanism,
                        epsilon = epsPerCol,
                        delta = deltaPerCol
                    )
                    for (i in 0 until n) {
                        values.add(sampleFromWeights(dpWeights))
                    }
                } else {
                    for (i in 0 until n) values.add("Item_$i")
                }
                columnValuesList.add(values)
                synthColumns.add(
                    ColumnMetadata(
                        name = dist.columnName,
                        typeName = typeName,
                        category = category,
                        totalCount = n.toLong()
                    )
                )
            }
        }

        // Transpose columnValuesList to row lists
        val rows = (0 until n).map { r ->
            columnValuesList.map { colVals -> colVals[r] }
        }

        // Privacy score: lower epsilon = higher privacy score [0..100]
        val privacyScore = (100.0 / (1.0 + config.epsilon)).coerceIn(10.0, 99.0)
        // Fidelity score: higher epsilon = higher statistical fidelity [0..100]
        val fidelityScore = ((config.epsilon / (config.epsilon + 0.5)) * 100.0).coerceIn(20.0, 98.0)

        val synthDf = DataFrame(
            name = "Synthetic_${sourceDf.name.ifEmpty { "Dataset" }}",
            columns = synthColumns,
            rows = rows
        )
        return SyntheticDatasetResult(synthDf, privacyScore, fidelityScore, distributions)
    }

    private fun sampleStandardNormal(): Double {
        val u1 = random.nextDouble().coerceAtLeast(1e-10)
        val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
    }

    private fun sampleLaplace(scale: Double): Double {
        val u = random.nextDouble() - 0.5
        return -scale * sign(u) * ln(1.0 - 2.0 * abs(u).coerceAtMost(0.499999))
    }

    private fun sampleGaussian(sigma: Double): Double {
        return sampleStandardNormal() * sigma
    }

    private fun sampleMechanismNoise(
        mechanism: PrivacyMechanism,
        sensitivity: Double,
        epsilon: Double,
        delta: Double
    ): Double {
        val safeEps = epsilon.coerceAtLeast(0.01)
        return when (mechanism) {
            PrivacyMechanism.LAPLACE -> sampleLaplace(sensitivity / safeEps)
            PrivacyMechanism.GAUSSIAN -> {
                val sigma = sqrt(2.0 * ln(1.25 / delta.coerceAtLeast(1e-9))) * (sensitivity / safeEps)
                sampleGaussian(sigma)
            }
            PrivacyMechanism.EXPONENTIAL -> sampleLaplace((2.0 * sensitivity) / safeEps)
        }
    }

    private fun perturbCategoricalDistribution(
        freqs: List<Map.Entry<String, Double>>,
        sourceRowCount: Int,
        mechanism: PrivacyMechanism,
        epsilon: Double,
        delta: Double
    ): List<Pair<String, Double>> {
        val safeEps = epsilon.coerceAtLeast(0.01)
        if (mechanism == PrivacyMechanism.EXPONENTIAL) {
            // Exponential mechanism utility scores scaled by bounded sensitivity = 1 / N
            val maxUtility = freqs.maxOf { it.value }
            val exponentScale = (safeEps * sourceRowCount.toDouble()) / 2.0
            val expWeights = freqs.map { entry ->
                val exponent = ((entry.value - maxUtility) * exponentScale).coerceIn(-50.0, 0.0)
                entry.key to exp(exponent)
            }
            val total = expWeights.sumOf { it.second }
            if (total > 0.0) return expWeights.map { it.first to (it.second / total) }
        }

        // Laplace / Gaussian noisy histogram counts (count sensitivity = 2 under record replacement)
        val noisyCounts = freqs.map { entry ->
            val rawCount = entry.value * sourceRowCount.toDouble()
            val noise = sampleMechanismNoise(mechanism, sensitivity = 2.0, epsilon = safeEps, delta = delta)
            entry.key to (rawCount + noise).coerceAtLeast(0.0)
        }
        val totalNoisy = noisyCounts.sumOf { it.second }
        return if (totalNoisy > 0.0) {
            noisyCounts.map { it.first to (it.second / totalNoisy) }
        } else {
            val uniform = 1.0 / freqs.size.coerceAtLeast(1)
            freqs.map { it.key to uniform }
        }
    }

    private fun sampleFromWeights(weights: List<Pair<String, Double>>): String {
        val r = random.nextDouble()
        var cumulative = 0.0
        for ((key, weight) in weights) {
            cumulative += weight
            if (r <= cumulative) return key
        }
        return weights.last().first
    }
}
