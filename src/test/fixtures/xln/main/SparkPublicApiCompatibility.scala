package xln.main

import org.apache.spark.SparkConf
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import xln.common.config.SparkConfig

/** Compiled as a downstream Scala consumer, with Spark provided only for verification. */
object SparkPublicApiCompatibility {
  def main(args: Array[String]): Unit = {
    assert(scala.util.Properties.versionNumberString == "2.13.18")
    val configuration = new SparkConfig()
      .setLocalHost(true)
      .setMasterUrl("local[1]")
      .setDriverPort("51001")
      .setTimeout("45s")
    val spark: SparkConf = SparkConfig.build(configuration)
    assert(spark.get("spark.master") == "local[1]")
    assert(spark.get("spark.driver.host") == "127.0.0.1")
    assert(spark.get("spark.driver.port") == "51001")
    assert(spark.get("spark.network.timeout") == "45s")

    val context = new GenericApplicationContext()
    var received: ConfigurableApplicationContext = null
    val runner: SparkRunner = new SparkRunner {
      override def run(application: ConfigurableApplicationContext): Unit = {
        received = application
      }
    }
    try {
      runner.run(context)
      assert(received eq context)
    } finally {
      context.close()
    }
  }
}
