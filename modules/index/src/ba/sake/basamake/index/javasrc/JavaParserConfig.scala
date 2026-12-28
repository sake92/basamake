package ba.sake.basamake.index.javasrc

import com.github.javaparser.ParserConfiguration

object JavaParserConfig {
  /** Parse any Java version without validating features against a language level:
    * the build's compiler does that, and `isSuccessful` must mean "no syntax errors". */
  def raw: ParserConfiguration =
    new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.RAW)
}
